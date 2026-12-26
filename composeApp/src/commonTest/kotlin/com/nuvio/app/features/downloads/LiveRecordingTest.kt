package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LiveRecordingTest {

    @Test
    fun recordingSourceKindByUrl() {
        assertEquals(
            LiveRecordingSourceKind.Hls,
            liveRecordingSourceKind("https://cdn.example/live/channel.m3u8?token=abc"),
        )
        assertEquals(
            LiveRecordingSourceKind.DirectStream,
            liveRecordingSourceKind("https://cdn.example/live/channel.ts"),
        )
        // Token URL without extension: sniffed in the transfer.
        assertEquals(
            LiveRecordingSourceKind.DirectStream,
            liveRecordingSourceKind("https://cdn.example/watch?id=1"),
        )
        assertEquals(
            LiveRecordingSourceKind.Unsupported,
            liveRecordingSourceKind("https://cdn.example/manifest.mpd"),
        )
        assertEquals(
            LiveRecordingSourceKind.Unsupported,
            liveRecordingSourceKind("rtsp://cdn.example/channel"),
        )
        assertEquals(
            LiveRecordingSourceKind.Unsupported,
            liveRecordingSourceKind("rtmp://cdn.example/channel"),
        )
        assertEquals(LiveRecordingSourceKind.Unsupported, liveRecordingSourceKind(""))
        assertEquals(LiveRecordingSourceKind.Unsupported, liveRecordingSourceKind(null))
    }

    @Test
    fun playlistSniffReadsBodyNotUrl() {
        // Real playlist, with or without BOM/leading whitespace.
        assertTrue(looksLikeHlsPlaylist("#EXTM3U\n#EXT-X-TARGETDURATION:6\n"))
        assertTrue(looksLikeHlsPlaylist("\uFEFF#EXTM3U\n"))
        assertTrue(looksLikeHlsPlaylist("  \n#EXTM3U\n"))
        // Direct TS served from a .m3u8 URL (channel without a guide,
        // teste 10009): sync byte head is not a playlist, so the
        // transfer copies it as a direct stream instead of buffering
        // it whole forever at 0 B.
        assertFalse(looksLikeHlsPlaylist("\u0047\u0040\u0011\u0010binary-ts-head"))
        assertFalse(looksLikeHlsPlaylist(""))
        assertFalse(looksLikeHlsPlaylist("#EXTINF:6.0,\nseg.ts\n"))
    }

    @Test
    fun recordingStopAtProgramEndOrCap() {
        val start = 1_000_000L
        // Manual recording: only the duration cap stops it.
        assertEquals(start + RECORDING_MAX_DURATION_MS, recordingStopAtEpochMs(start, null))
        // Program end inside the cap wins.
        assertEquals(start + 1_800_000L, recordingStopAtEpochMs(start, start + 1_800_000L))
        // Program longer than the cap is shortened, and says so.
        val longProgramEnd = start + RECORDING_MAX_DURATION_MS + 3_600_000L
        assertEquals(start + RECORDING_MAX_DURATION_MS, recordingStopAtEpochMs(start, longProgramEnd))
        assertTrue(recordingPlannedEndWasCapped(start, longProgramEnd))
        assertFalse(recordingPlannedEndWasCapped(start, start + 1_800_000L))
        assertFalse(recordingPlannedEndWasCapped(start, null))
        // A planned end in the past is ignored (manual cap applies).
        assertEquals(start + RECORDING_MAX_DURATION_MS, recordingStopAtEpochMs(start, start - 1L))
    }

    @Test
    fun livePlaylistPollsOnlyRecordNewSegments() {
        val first = parseHlsPlaylist(
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:6.0,
            seg100.ts
            #EXTINF:6.0,
            seg101.ts
            """.trimIndent(),
        )
        val media = assertIs<HlsPlaylist.Media>(first)
        assertTrue(media.isLive)
        assertFalse(media.isEncrypted)
        assertEquals(6_000L, media.targetDurationMs)
        val recorded = media.segments
            .map { segment -> liveSegmentKey(segment.uri, segment.byteRange) }
            .toSet()

        val second = parseHlsPlaylist(
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:101
            #EXTINF:6.0,
            seg101.ts
            #EXTINF:6.0,
            seg102.ts
            """.trimIndent(),
        )
        val nextMedia = assertIs<HlsPlaylist.Media>(second)
        assertEquals(
            listOf("seg102.ts"),
            newLiveSegments(nextMedia.segments, recorded).map { it.uri },
        )
    }

    @Test
    fun livePlaylistEndListAndEncryptionParse() {
        val ended = parseHlsPlaylist(
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            last.ts
            #EXT-X-ENDLIST
            """.trimIndent(),
        )
        assertFalse(assertIs<HlsPlaylist.Media>(ended).isLive)

        val encrypted = parseHlsPlaylist(
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXTINF:4.0,
            seg.ts
            """.trimIndent(),
        )
        assertTrue(assertIs<HlsPlaylist.Media>(encrypted).isEncrypted)
    }

    @Test
    fun recordingItemIsIsolatedFromTitleDownloads() {
        val recording = DownloadItem(
            id = "rec1",
            contentType = "recording",
            parentMetaId = "live-recording:rec1",
            parentMetaType = "recording",
            videoId = "channel-1",
            title = "Programa",
            streamTitle = "Canal",
            providerName = "Live TV",
            sourceUrl = "https://cdn.example/live.m3u8",
            fileName = "Canal - Programa_rec1.ts",
            status = DownloadStatus.Downloading,
            recordingChannelName = "Canal",
            recordingProgramTitle = "Programa",
            recordingStartedAtEpochMs = 1_000L,
            createdAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )
        assertTrue(recording.isRecording)
        assertFalse(recording.isClip)
        assertFalse(recording.isEpisode)
        // Never resumable, never replaces another item.
        assertFalse(recording.copy(status = DownloadStatus.Failed).isResumable)
        assertEquals("recording|rec1", recording.logicalContentKey)
        assertEquals(null, recording.showKey)
    }
}
