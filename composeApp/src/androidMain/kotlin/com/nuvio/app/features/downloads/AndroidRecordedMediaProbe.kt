package com.nuvio.app.features.downloads

import android.media.MediaMetadataRetriever
import java.io.File
import java.io.RandomAccessFile

// Frente 2 (teste 10009): duracao real do arquivo de gravacao/trecho no
// fechamento. O TS/fMP4 concatenado nao declara duracao que o player
// leia (barra 00:00), entao o item guarda a duracao sondada aqui em
// mediaDurationMs. Ordem: retriever da plataforma, PCR do TS
// (inicio/fim), mvhd/tfdt do fMP4. Tudo com leitura limitada e
// runCatching: sondar nunca derruba o fechamento — sem sonda, quem
// chama cai no relogio da gravacao / faixa do trecho.

internal fun probeRecordedMediaDurationMs(file: File): Long? {
    if (!file.isFile || file.length() <= 0L) return null
    return retrieverDurationMs(file)
        ?: tsPcrDurationMs(file)
        ?: fragmentedMp4DurationMs(file)
}

private fun validDurationMs(durationMs: Long?): Long? =
    durationMs?.takeIf { it in 1_000L..MAX_PROBED_DURATION_MS }

private fun retrieverDurationMs(file: File): Long? = runCatching {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.absolutePath)
        validDurationMs(
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull(),
        )
    } finally {
        runCatching { retriever.release() }
    }
}.getOrNull()

// ---------------------------------------------------------------------------
// TS: PCR (relogio de 90 kHz) do inicio e do fim do arquivo.
// ---------------------------------------------------------------------------

private fun tsPcrDurationMs(file: File): Long? = runCatching {
    val fileLength = file.length()
    val head = readRange(file, 0L, minOf(fileLength, PCR_SEARCH_BYTES))
    val tailStart = maxOf(0L, fileLength - PCR_SEARCH_BYTES)
    val tail = readRange(file, tailStart, fileLength - tailStart)
    val firstPcrByPid = firstPcrValues(head)
    if (firstPcrByPid.isEmpty()) return@runCatching null
    val lastPcrByPid = lastPcrValues(tail)
    firstPcrByPid.entries
        .mapNotNull { (pid, firstPcr) ->
            val lastPcr = lastPcrByPid[pid] ?: return@mapNotNull null
            val delta90kHz = (lastPcr - firstPcr).mod(PCR_WRAP_90KHZ)
            validDurationMs(delta90kHz / 90L)
        }
        // O PID do PCR e um so; PIDs secundarios com PCR marcam o mesmo
        // relogio. O maior delta valido e o do relogio principal.
        .maxOrNull()
}.getOrNull()

private fun readRange(file: File, start: Long, length: Long): ByteArray {
    val bytes = ByteArray(length.toInt())
    RandomAccessFile(file, "r").use { input ->
        input.seek(start)
        input.readFully(bytes)
    }
    return bytes
}

/** Primeiro PCR de cada PID no trecho, alinhado ao sync de 188 B. */
private fun firstPcrValues(bytes: ByteArray): Map<Int, Long> {
    val values = mutableMapOf<Int, Long>()
    forEachTsPacket(bytes) { packetStart ->
        val pcr = packetPcr(bytes, packetStart) ?: return@forEachTsPacket
        values.putIfAbsent(pcr.first, pcr.second)
    }
    return values
}

/** Ultimo PCR de cada PID no trecho, alinhado ao sync de 188 B. */
private fun lastPcrValues(bytes: ByteArray): Map<Int, Long> {
    val values = mutableMapOf<Int, Long>()
    forEachTsPacket(bytes) { packetStart ->
        val pcr = packetPcr(bytes, packetStart) ?: return@forEachTsPacket
        values[pcr.first] = pcr.second
    }
    return values
}

private inline fun forEachTsPacket(bytes: ByteArray, action: (packetStart: Int) -> Unit) {
    val syncOffset = findTsSyncOffset(bytes) ?: return
    var packetStart = syncOffset
    while (packetStart + TS_PACKET_SIZE <= bytes.size) {
        if (bytes[packetStart] == TS_SYNC_BYTE) action(packetStart)
        packetStart += TS_PACKET_SIZE
    }
}

private fun findTsSyncOffset(bytes: ByteArray): Int? {
    val searchLimit = minOf(bytes.size - 2 * TS_PACKET_SIZE, TS_PACKET_SIZE)
    if (searchLimit < 0) return null
    for (offset in 0..searchLimit) {
        if (bytes[offset] == TS_SYNC_BYTE &&
            bytes[offset + TS_PACKET_SIZE] == TS_SYNC_BYTE &&
            bytes[offset + 2 * TS_PACKET_SIZE] == TS_SYNC_BYTE
        ) {
            return offset
        }
    }
    return null
}

/** (pid, PCR base em 90 kHz) do pacote, ou null sem PCR nele. */
private fun packetPcr(bytes: ByteArray, packetStart: Int): Pair<Int, Long>? {
    val pid = ((bytes[packetStart + 1].toInt() and 0x1F) shl 8) or
        (bytes[packetStart + 2].toInt() and 0xFF)
    val adaptationControl = (bytes[packetStart + 3].toInt() shr 4) and 0x3
    if (adaptationControl != 2 && adaptationControl != 3) return null
    val adaptationLength = bytes[packetStart + 4].toInt() and 0xFF
    if (adaptationLength < 7) return null
    val flags = bytes[packetStart + 5].toInt() and 0xFF
    if (flags and 0x10 == 0) return null
    val pcrBase = ((bytes[packetStart + 6].toLong() and 0xFF) shl 25) or
        ((bytes[packetStart + 7].toLong() and 0xFF) shl 17) or
        ((bytes[packetStart + 8].toLong() and 0xFF) shl 9) or
        ((bytes[packetStart + 9].toLong() and 0xFF) shl 1) or
        ((bytes[packetStart + 10].toLong() and 0xFF) shr 7)
    return pid to pcrBase
}

// ---------------------------------------------------------------------------
// fMP4: mvhd quando declara; senao tfdt (inicio de cada fragmento) com
// o timescale do mdhd, mais um fragmento medio no fim.
// ---------------------------------------------------------------------------

private fun fragmentedMp4DurationMs(file: File): Long? = runCatching {
    RandomAccessFile(file, "r").use { input ->
        val fileLength = input.length()
        var movieTimescale = 0L
        var movieDuration = 0L
        var trackTimescale = 0L
        val fragmentStarts = mutableListOf<Long>()
        forEachTopLevelBox(input, fileLength) { type, contentStart, contentLength ->
            when (type) {
                "moov" -> {
                    val moov = readBoxContent(input, contentStart, contentLength)
                        ?: return@forEachTopLevelBox
                    parseMovieBox(moov)?.let { (timescale, duration, trackScale) ->
                        movieTimescale = timescale
                        movieDuration = duration
                        trackTimescale = trackScale
                    }
                }
                "moof" -> {
                    val moof = readBoxContent(input, contentStart, contentLength)
                        ?: return@forEachTopLevelBox
                    fragmentStarts += parseFragmentStarts(moof)
                }
            }
        }
        if (movieTimescale > 0L && movieDuration > 0L) {
            return@use validDurationMs(movieDuration * 1_000L / movieTimescale)
        }
        if (trackTimescale <= 0L || fragmentStarts.size < 2) return@use null
        val firstStart = fragmentStarts.min()
        val lastStart = fragmentStarts.max()
        if (lastStart <= firstStart) return@use null
        val averageFragment = (lastStart - firstStart) / (fragmentStarts.size - 1)
        validDurationMs((lastStart - firstStart + averageFragment) * 1_000L / trackTimescale)
    }
}.getOrNull()

private inline fun forEachTopLevelBox(
    input: RandomAccessFile,
    fileLength: Long,
    action: (type: String, contentStart: Long, contentLength: Long) -> Unit,
) {
    var position = 0L
    var boxes = 0
    while (position + 8L <= fileLength && boxes < MAX_BOXES_SCANNED) {
        input.seek(position)
        val size32 = input.readInt().toLong() and 0xFFFF_FFFFL
        val type = ByteArray(4).also { input.readFully(it) }.toString(Charsets.US_ASCII)
        var headerLength = 8L
        val boxSize = when (size32) {
            1L -> {
                headerLength = 16L
                input.readLong()
            }
            0L -> fileLength - position
            else -> size32
        }
        if (boxSize < headerLength || position + boxSize > fileLength) return
        action(type, position + headerLength, boxSize - headerLength)
        position += boxSize
        boxes += 1
    }
}

private fun readBoxContent(
    input: RandomAccessFile,
    contentStart: Long,
    contentLength: Long,
): ByteArray? {
    if (contentLength <= 0L || contentLength > MAX_BOX_CONTENT_BYTES) return null
    val bytes = ByteArray(contentLength.toInt())
    input.seek(contentStart)
    input.readFully(bytes)
    return bytes
}

/** (timescale do filme, duracao do mvhd, timescale da 1a faixa). */
private fun parseMovieBox(moov: ByteArray): Triple<Long, Long, Long>? {
    var movieTimescale = 0L
    var movieDuration = 0L
    var trackTimescale = 0L
    forEachChildBox(moov, 0, moov.size) { type, contentStart, contentLength ->
        when (type) {
            "mvhd" -> {
                val parsed = parseTimescaleDuration(moov, contentStart, contentLength)
                if (parsed != null) {
                    movieTimescale = parsed.first
                    movieDuration = parsed.second
                }
            }
            "trak" -> {
                if (trackTimescale <= 0L) {
                    trackTimescale = parseTrackTimescale(moov, contentStart, contentLength)
                }
            }
        }
    }
    if (movieTimescale <= 0L && trackTimescale <= 0L) return null
    return Triple(movieTimescale, movieDuration, trackTimescale)
}

private fun parseTrackTimescale(trakParent: ByteArray, start: Int, length: Int): Long {
    var timescale = 0L
    forEachChildBox(trakParent, start, length) { type, contentStart, contentLength ->
        if (type == "mdia") {
            forEachChildBox(trakParent, contentStart, contentLength) { childType, childStart, childLength ->
                if (childType == "mdhd" && timescale <= 0L) {
                    timescale = parseTimescaleDuration(trakParent, childStart, childLength)
                        ?.first ?: 0L
                }
            }
        }
    }
    return timescale
}

/** (timescale, duracao) de mvhd/mdhd versao 0 ou 1. */
private fun parseTimescaleDuration(
    bytes: ByteArray,
    contentStart: Int,
    contentLength: Int,
): Pair<Long, Long>? {
    if (contentLength < 4) return null
    val version = bytes[contentStart].toInt() and 0xFF
    return when (version) {
        1 -> {
            if (contentLength < 32) return null
            val timescale = readUnsignedInt(bytes, contentStart + 20)
            val duration = readUnsignedLong(bytes, contentStart + 24)
            if (timescale > 0L) timescale to duration else null
        }
        else -> {
            if (contentLength < 20) return null
            val timescale = readUnsignedInt(bytes, contentStart + 12)
            val duration = readUnsignedInt(bytes, contentStart + 16)
            if (timescale > 0L) timescale to duration else null
        }
    }
}

/** baseMediaDecodeTime de cada traf/tfdt do moof. */
private fun parseFragmentStarts(moof: ByteArray): List<Long> {
    val starts = mutableListOf<Long>()
    forEachChildBox(moof, 0, moof.size) { type, contentStart, contentLength ->
        if (type == "traf") {
            forEachChildBox(moof, contentStart, contentLength) { childType, childStart, childLength ->
                if (childType == "tfdt" && childLength >= 8) {
                    val version = moof[childStart].toInt() and 0xFF
                    val decodeTime = if (version == 1 && childLength >= 12) {
                        readUnsignedLong(moof, childStart + 4)
                    } else {
                        readUnsignedInt(moof, childStart + 4)
                    }
                    starts += decodeTime
                }
            }
        }
    }
    return starts
}

private inline fun forEachChildBox(
    bytes: ByteArray,
    start: Int,
    length: Int,
    action: (type: String, contentStart: Int, contentLength: Int) -> Unit,
) {
    var position = start
    val end = start + length
    while (position + 8 <= end) {
        val size32 = readUnsignedInt(bytes, position)
        val type = bytes.copyOfRange(position + 4, position + 8).toString(Charsets.US_ASCII)
        var headerLength = 8
        val boxSize = when (size32) {
            1L -> {
                if (position + 16 > end) return
                headerLength = 16
                readUnsignedLong(bytes, position + 8)
            }
            0L -> (end - position).toLong()
            else -> size32
        }
        if (boxSize < headerLength || position + boxSize > end) return
        action(type, position + headerLength, (boxSize - headerLength).toInt())
        position += boxSize.toInt()
    }
}

private fun readUnsignedInt(bytes: ByteArray, offset: Int): Long =
    ((bytes[offset].toLong() and 0xFF) shl 24) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
        (bytes[offset + 3].toLong() and 0xFF)

private fun readUnsignedLong(bytes: ByteArray, offset: Int): Long =
    (readUnsignedInt(bytes, offset) shl 32) or readUnsignedInt(bytes, offset + 4)

private const val TS_PACKET_SIZE = 188
private const val TS_SYNC_BYTE: Byte = 0x47
private const val PCR_SEARCH_BYTES = 1024L * 1024L
private const val PCR_WRAP_90KHZ = 1L shl 33
private const val MAX_PROBED_DURATION_MS = 12L * 60L * 60L * 1_000L
private const val MAX_BOXES_SCANNED = 100_000
private const val MAX_BOX_CONTENT_BYTES = 8L * 1024L * 1024L
