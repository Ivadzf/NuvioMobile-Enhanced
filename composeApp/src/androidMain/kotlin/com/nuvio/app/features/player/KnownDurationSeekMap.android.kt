@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.app.features.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import com.nuvio.app.core.logging.InAppLogger
import java.io.File
import java.io.RandomAccessFile
import java.net.URI

// Frente 2 (teste 10009): a gravacao de canal e o trecho HLS sao arquivos
// TS/fMP4 concatenados sem duracao no container. O extractor do Media3
// reporta SeekMap.Unseekable(TIME_UNSET) p/ eles (sem PCR legivel no TS,
// mvhd zerado no fMP4 ao vivo): a barra ficava 00:00 e o seek nao andava,
// mesmo o item sabendo quanto dura (tempo gravado / faixa do trecho).
//
// Este wrapper nao mexe em amostra nenhuma: so troca um SeekMap
// unseekable por um proporcional (tempo -> byte pela fracao do arquivo,
// que num TS/fMP4 de bitrate ~constante cai a poucos segundos do alvo).
// Alinhamento: TS na fronteira de pacote de 188 B (o extractor acha o
// sync seguinte) e fMP4 no inicio do moof anterior ao alvo, porque o
// FragmentedMp4Extractor nao se recupera de um seek no meio do mdat.
// SeekMap seekable com duracao propria (arquivo normal) passa intacto.

internal class KnownDurationExtractorsFactory(
    private val delegate: ExtractorsFactory,
    private val durationMs: Long,
    private val sourceUrl: String,
) : ExtractorsFactory {

    // Varredura de moofs (so cabecalhos de box) uma vez por fonte, na
    // thread de loading do extractor que pedir o SeekMap.
    private val moofOffsets: List<Long> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        scanMoofOffsets(sourceUrl)
    }

    override fun createExtractors(): Array<Extractor> = wrap(delegate.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        wrap(delegate.createExtractors(uri, responseHeaders))

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> =
        Array<Extractor>(extractors.size) { index ->
            KnownDurationExtractor(extractors[index], durationMs) { moofOffsets }
        }
}

private class KnownDurationExtractor(
    private val delegate: Extractor,
    private val durationMs: Long,
    private val moofOffsets: () -> List<Long>,
) : RewrappableExtractor {
    override val wrappedExtractor: Extractor get() = delegate

    override fun rewrap(inner: Extractor): Extractor =
        KnownDurationExtractor(inner, durationMs, moofOffsets)

    // Comprimento total do arquivo, lido na primeira leitura (posicao 0);
    // leituras pos-seek trazem so o restante.
    private var inputLength: Long = C.LENGTH_UNSET

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.getSniffFailureDetails()

    override fun init(output: ExtractorOutput) {
        delegate.init(KnownDurationExtractorOutput(output, durationMs, { inputLength }, moofOffsets))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (inputLength == C.LENGTH_UNSET && input.length != C.LENGTH_UNSET) {
            inputLength = input.position + input.length
        }
        return delegate.read(input, seekPosition)
    }

    override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)

    override fun release() = delegate.release()

    override fun getUnderlyingImplementation(): Extractor = delegate.getUnderlyingImplementation()
}

private class KnownDurationExtractorOutput(
    private val delegate: ExtractorOutput,
    private val durationMs: Long,
    private val inputLength: () -> Long,
    private val moofOffsets: () -> List<Long>,
) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput = delegate.track(id, type)

    override fun endTracks() = delegate.endTracks()

    override fun seekMap(seekMap: SeekMap) {
        if (seekMap.isSeekable && seekMap.durationUs > 0L) {
            delegate.seekMap(seekMap)
            return
        }
        val durationUs = durationMs * 1_000L
        val length = inputLength()
        if (length <= 0L) {
            // Sem comprimento nao ha mapa proporcional; ao menos a
            // duracao conhecida chega ao player (barra/total certos).
            delegate.seekMap(SeekMap.Unseekable(durationUs))
            return
        }
        InAppLogger.info(
            "Player/Android",
            "known-duration seek map durationMs=$durationMs bytes=$length " +
                "moofs=${moofOffsets().size}",
        )
        delegate.seekMap(
            ProportionalSeekMap(
                durationUs = durationUs,
                inputLength = length,
                moofOffsets = moofOffsets(),
            ),
        )
    }
}

/** Tempo -> byte proporcional, alinhado p/ TS (188 B) ou fMP4 (moof). */
private class ProportionalSeekMap(
    private val durationUs: Long,
    private val inputLength: Long,
    private val moofOffsets: List<Long>,
) : SeekMap {
    override fun isSeekable(): Boolean = true

    override fun getDurationUs(): Long = durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val targetUs = timeUs.coerceIn(0L, durationUs)
        val proportional = if (durationUs > 0L) {
            (inputLength.toDouble() * targetUs.toDouble() / durationUs.toDouble()).toLong()
        } else {
            0L
        }
        val position = alignPosition(proportional).coerceIn(0L, inputLength)
        val pointTimeUs = if (inputLength > 0L) {
            (durationUs.toDouble() * position.toDouble() / inputLength.toDouble()).toLong()
        } else {
            0L
        }
        return SeekMap.SeekPoints(SeekMap.SeekPoint(pointTimeUs, position))
    }

    private fun alignPosition(position: Long): Long {
        if (moofOffsets.isNotEmpty()) {
            // Ultimo moof ate o alvo; antes do primeiro, o primeiro.
            var aligned = moofOffsets.first()
            for (offset in moofOffsets) {
                if (offset > position) break
                aligned = offset
            }
            return aligned
        }
        return position - position % TS_PACKET_SIZE
    }

    private companion object {
        const val TS_PACKET_SIZE = 188L
    }
}

/**
 * Offsets dos boxes `moof` de um fMP4 local, so pelos cabecalhos de box
 * de topo (pula o mdat por seek). Vazio p/ TS, content:// ou qualquer
 * arquivo que nao seja fMP4 legivel — ai vale o alinhamento TS.
 */
private fun scanMoofOffsets(sourceUrl: String): List<Long> {
    val file = runCatching {
        if (sourceUrl.startsWith("file:", ignoreCase = true)) File(URI(sourceUrl)) else null
    }.getOrNull() ?: return emptyList()
    if (!file.isFile || file.length() <= 0L) return emptyList()
    return runCatching {
        val offsets = mutableListOf<Long>()
        RandomAccessFile(file, "r").use { input ->
            val fileLength = input.length()
            var position = 0L
            var boxes = 0
            while (position + 8L <= fileLength && boxes < MAX_BOXES_SCANNED) {
                input.seek(position)
                val size32 = input.readInt().toLong() and 0xFFFF_FFFFL
                val type = ByteArray(4).also { input.readFully(it) }
                    .toString(Charsets.US_ASCII)
                val boxSize = when (size32) {
                    1L -> input.readLong()
                    0L -> fileLength - position
                    else -> size32
                }
                if (boxSize < 8L || position + boxSize > fileLength) break
                if (type == "moof") offsets += position
                position += boxSize
                boxes += 1
            }
        }
        // So e fMP4 de verdade com moof; sem ele, alinhamento TS.
        offsets
    }.getOrDefault(emptyList())
}

private const val MAX_BOXES_SCANNED = 100_000
