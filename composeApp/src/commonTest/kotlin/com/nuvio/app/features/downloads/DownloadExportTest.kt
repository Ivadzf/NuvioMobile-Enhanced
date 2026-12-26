package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadExportTest {

    private fun clipItem(): DownloadItem = DownloadItem(
        id = "clip1",
        contentType = "series",
        parentMetaId = "tt123",
        parentMetaType = "series",
        videoId = "tt123:1:2",
        title = "Série Boa",
        seasonNumber = 1,
        episodeNumber = 2,
        streamTitle = "Fonte",
        providerName = "Fonte",
        sourceUrl = "https://cdn.example/v/master.m3u8?token=segredo",
        localFileUri = "file:///data/downloads/Serie_Boa_clip_clip1.ts",
        fileName = "Serie_Boa_S01E02_clip_12-34_13-04_clip1.ts",
        status = DownloadStatus.Completed,
        clipStartMs = 754_000L,
        clipEndMs = 784_000L,
        createdAtEpochMs = 1_000L,
        updatedAtEpochMs = 1_000L,
    )

    private fun recordingItem(): DownloadItem = DownloadItem(
        id = "rec1",
        contentType = "recording",
        parentMetaId = "live-recording:rec1",
        parentMetaType = "recording",
        videoId = "channel-1",
        title = "Jornal da Noite",
        streamTitle = "Canal Um",
        providerName = "Live TV",
        sourceUrl = "https://cdn.example/live.m3u8?token=segredo",
        localFileUri = "file:///data/downloads/Canal_Um_rec1.ts",
        fileName = "Canal_Um_-_Jornal_da_Noite_rec1.ts",
        status = DownloadStatus.Completed,
        recordingChannelName = "Canal Um",
        recordingProgramTitle = "Jornal da Noite",
        recordingStartedAtEpochMs = 1_767_225_600_000L,
        recordingEndedAtEpochMs = 1_767_229_200_000L,
        createdAtEpochMs = 1_000L,
        updatedAtEpochMs = 1_000L,
    )

    @Test
    fun clipExportNameHasTitleEpisodeAndTimes() {
        val name = clipItem().exportFileName()
        assertEquals("Série Boa S01E02 clip 12-34_13-04.ts", name)
        // Never the internal id suffix, never anything from the source URL.
        assertFalse(name.contains("clip1"))
        assertFalse(name.contains("segredo"))
        assertFalse(name.contains("cdn.example"))
    }

    @Test
    fun clipExportNamePrefersActualCutTimes() {
        val name = clipItem().copy(
            clipActualStartMs = 750_000L,
            clipActualEndMs = 790_000L,
        ).exportFileName()
        assertEquals("Série Boa S01E02 clip 12-30_13-10.ts", name)
    }

    @Test
    fun recordingExportNameHasChannelProgramAndStamp() {
        val name = recordingItem().exportFileName()
        assertTrue(name.startsWith("Canal Um - Jornal da Noite "), name)
        assertTrue(name.endsWith(".ts"), name)
        assertFalse(name.contains("rec1"))
        assertFalse(name.contains("segredo"))
    }

    @Test
    fun fullDownloadExportNameAndMimeFollowSavedFile() {
        val movie = clipItem().copy(
            title = "Filme: A Volta",
            seasonNumber = null,
            episodeNumber = null,
            clipStartMs = null,
            clipEndMs = null,
            fileName = "Filme_A_Volta_clip1.mkv",
            localFileUri = "file:///data/downloads/Filme_A_Volta_clip1.mkv",
        )
        assertEquals("Filme A Volta.mkv", movie.exportFileName())
        assertEquals("video/x-matroska", movie.exportMimeType())
        assertEquals("video/mp2t", clipItem().exportMimeType())
        assertEquals(
            "video/mp4",
            clipItem().copy(fileName = "trecho.mp4").exportMimeType(),
        )
    }

    @Test
    fun onlyCompletedItemsWithFileAreExportable() {
        assertTrue(clipItem().isExportable)
        assertTrue(recordingItem().isExportable)
        assertFalse(clipItem().copy(status = DownloadStatus.Downloading).isExportable)
        assertFalse(recordingItem().copy(status = DownloadStatus.Downloading).isExportable)
        assertFalse(clipItem().copy(status = DownloadStatus.Paused).isExportable)
        assertFalse(clipItem().copy(localFileUri = null).isExportable)
        assertFalse(clipItem().copy(localFileUri = " ").isExportable)
    }
}
