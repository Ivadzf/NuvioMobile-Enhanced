package com.nuvio.app.features.downloads

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.Network
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_live_record_failed_empty
import okhttp3.ConnectionPool
import org.jetbrains.compose.resources.getString

internal class AndroidDownloadScheduler(val context: Context) {
    val store = AndroidDownloadStore(File(context.filesDir, "download-transfers"))
    val directory = File(context.filesDir, "downloads")
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        AndroidDownloadExport.initialize(context)
    }

    fun enqueue(item: DownloadItem): AndroidDownloadTransfer {
        val previous = store.get(item.fileName)
        val exportTreeUri = DownloadsSettingsRepository.run {
            ensureLoaded()
            downloadLocationUri.value
        }?.takeIf { it.isNotBlank() }
        val transfer = store.begin(item, exportTreeUri)
        previous?.takeIf { it.item.id == item.id }?.partialDocumentUri
            ?.takeIf { it != transfer.partialDocumentUri }
            ?.let { stale -> cleanupScope.launch { AndroidDownloadExport.delete(stale) } }
        val existing = previous?.generation == transfer.generation
        if (existing && Build.VERSION.SDK_INT >= 34) return transfer
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                check(jobScheduler().schedule(buildJob(transfer)) == JobScheduler.RESULT_SUCCESS) {
                    "Android could not start the download. Open the app and try again."
                }
            } else {
                val work = OneTimeWorkRequestBuilder<DownloadsTransferWorker>()
                    .setInputData(workDataOf(FILE_NAME to item.fileName, GENERATION to transfer.generation))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(if (mobileDataAllowed() || item.isRecording) NetworkType.CONNECTED else NetworkType.UNMETERED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
                val operation = WorkManager.getInstance(context).enqueueUniqueWork(
                    workName(transfer), if (existing) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE, work,
                )
                operation.result.addListener({
                    try {
                        operation.result.get()
                    } catch (error: Exception) {
                        fail(transfer, error)
                        notifyCurrent(item.fileName)
                    }
                }, ContextCompat.getMainExecutor(context))
            }
        } catch (error: Exception) {
            if (Build.VERSION.SDK_INT >= 34) {
                store.update(item.fileName, transfer.generation) {
                    it.copy(item = it.item.copy(status = DownloadStatus.Queued, errorMessage = null))
                }
                cancelScheduled(transfer)
                Log.w(TAG, "Download is queued until the app returns to foreground", error)
            } else {
                fail(transfer, error)
            }
        }
        return store.get(item.fileName) ?: transfer
    }

    @RequiresApi(34)
    internal fun buildJob(transfer: AndroidDownloadTransfer): JobInfo =
        JobInfo.Builder(transfer.jobId, ComponentName(context, DownloadsTransferJobService::class.java))
            .setUserInitiated(true)
            // Matches DownloadNetworkGuard's unmetered rule, so the queue and the OS agree.
            // A live recording runs on the connection the person is
            // watching on, mobile data included (the panel says so).
            .setRequiredNetworkType(if (mobileDataAllowed() || transfer.item.isRecording) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
            .setPersisted(true)
            .setEstimatedNetworkBytes(transfer.item.totalBytes ?: JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), 0L)
            .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .setExtras(PersistableBundle().apply {
                putString(FILE_NAME, transfer.item.fileName)
                putString(GENERATION, transfer.generation)
            })
            .build()

    private fun mobileDataAllowed(): Boolean {
        DownloadsSettingsRepository.ensureLoaded()
        return DownloadsSettingsRepository.allowMobileDataDownloads.value
    }

    @RequiresApi(34)
    private fun jobScheduler(): JobScheduler =
        context.getSystemService(JobScheduler::class.java).forNamespace(JOB_NAMESPACE)

    fun restore(item: DownloadItem): DownloadItem {
        var transfer = store.get(item.fileName)?.takeIf { it.item.id == item.id }
            ?: return when {
                item.isRecording && item.status == DownloadStatus.Downloading ->
                    finalizeRecordingPartial(item)
                item.status == DownloadStatus.Downloading ->
                    item.copy(status = DownloadStatus.Paused, errorMessage = null)
                else -> item
            }
        if (transfer.item.status == DownloadStatus.Downloading && Build.VERSION.SDK_INT >= 34 &&
            jobScheduler().getPendingJob(transfer.jobId) == null) {
            reschedule(item.fileName)
            transfer = store.get(item.fileName) ?: transfer
        }
        return if (item.status == DownloadStatus.Queued) item else transfer.item
    }

    fun reschedule(fileName: String) {
        val transfer = store.get(fileName) ?: return
        if (transfer.item.status != DownloadStatus.Downloading) return
        val scheduled = if (Build.VERSION.SDK_INT >= 34) {
            try {
                jobScheduler().schedule(buildJob(transfer)) == JobScheduler.RESULT_SUCCESS
            } catch (error: Exception) {
                Log.w(TAG, "Could not reschedule download $fileName", error)
                false
            }
        } else false
        if (!scheduled) {
            if (transfer.item.isRecording) {
                // No job will run it again: finalize what was recorded
                // instead of stranding the item in Downloading.
                val finalized = finalizeRecordingPartial(transfer.item)
                store.update(fileName, transfer.generation) {
                    it.copy(item = finalized, stopRequested = false)
                }?.let { DownloadsLiveStatusPlatform.notifyTransfer(it.item) }
            } else {
                pause(fileName)
            }
        }
    }

    /**
     * Closes a recording whose transfer is gone (process/job died and
     * nothing will resume it): a non-empty partial becomes the playable
     * file with a notice; nothing recorded fails clearly.
     */
    private fun finalizeRecordingPartial(item: DownloadItem): DownloadItem {
        val destination = File(directory, item.fileName)
        val partial = File(directory, "${item.fileName}.part")
        if (!destination.isFile && partial.isFile && partial.length() > 0L) {
            partial.renameTo(destination)
        }
        val now = System.currentTimeMillis()
        return if (destination.isFile && destination.length() > 0L) {
            item.copy(
                status = DownloadStatus.Completed,
                localFileUri = destination.toURI().toString(),
                downloadedBytes = destination.length(),
                totalBytes = destination.length(),
                errorMessage = null,
                mediaDurationMs = item.mediaDurationMs
                    ?: probeRecordedMediaDurationMs(destination),
                recordingEndedAtEpochMs = item.recordingEndedAtEpochMs ?: now,
                recordingNotice = item.recordingNotice
                    ?: RecordingNotice.RESUMED_AFTER_RESTART,
                updatedAtEpochMs = now,
            )
        } else {
            item.copy(
                status = DownloadStatus.Failed,
                errorMessage = runBlocking {
                    getString(Res.string.player_live_record_failed_empty)
                },
                recordingEndedAtEpochMs = item.recordingEndedAtEpochMs ?: now,
                updatedAtEpochMs = now,
            )
        }
    }

    /**
     * Stops a live recording: the transfer finalizes the partial file
     * as Completed. False when no running recording owns the item.
     */
    fun requestStopRecording(fileName: String, downloadId: String): Boolean {
        val transfer = store.get(fileName)?.takeIf { it.item.id == downloadId } ?: return false
        if (!transfer.item.isRecording || transfer.item.status != DownloadStatus.Downloading) {
            return false
        }
        val updated = store.update(fileName, transfer.generation) {
            it.copy(stopRequested = true)
        }
        updated?.let { DownloadsLiveStatusPlatform.notifyTransfer(it.item) }
        return updated != null
    }

    fun pause(fileName: String) {
        val transfer = store.get(fileName) ?: return
        if (transfer.item.isRecording) {
            // Pausing a recording would strand it: stop and finalize.
            requestStopRecording(fileName, transfer.item.id)
            return
        }
        if (transfer.item.status != DownloadStatus.Downloading) return
        val paused = store.update(fileName, transfer.generation) {
            it.copy(item = it.item.copy(status = DownloadStatus.Paused, errorMessage = null))
        }
        cancelScheduled(transfer)
        paused?.let { DownloadsLiveStatusPlatform.notifyTransfer(it.item) }
    }

    fun remove(fileName: String) {
        val transfer = store.get(fileName)
        store.remove(fileName)
        transfer?.let(::cancelScheduled)
        transfer?.let { DownloadsLiveStatusPlatform.removeNotification(it.item.id) }
        cleanupScope.launch {
            lock(fileName).withLock {
                if (store.get(fileName) == null) {
                    File(directory, "$fileName.part").delete()
                    transfer?.partialDocumentUri?.let(AndroidDownloadExport::delete)
                    DownloadSubtitleStorage(File(directory, fileName).toURI().toString()).remove()
                }
            }
        }
    }

    fun clearUnfinishedTransfers() {
        store.transfers.value.values
            .filter { it.item.status != DownloadStatus.Completed }
            .map { it.item.fileName }
            .forEach(::remove)
    }

    private fun cancelScheduled(transfer: AndroidDownloadTransfer) {
        if (Build.VERSION.SDK_INT >= 34) jobScheduler().cancel(transfer.jobId)
        else WorkManager.getInstance(context).cancelUniqueWork(workName(transfer))
    }

    suspend fun execute(
        transfer: AndroidDownloadTransfer,
        network: Network? = null,
        onProgress: (AndroidDownloadTransfer) -> Unit,
    ): Boolean = lock(transfer.item.fileName).withLock {
        val fileName = transfer.item.fileName
        if (!isActive(transfer)) return@withLock false
        val destination = File(directory, fileName)
        val client = if (network != null) {
            downloadHttpClient.newBuilder()
                .socketFactory(network.socketFactory)
                .dns { network.getAllByName(it).toList() }
                .connectionPool(ConnectionPool())
                .build()
        } else downloadHttpClient
        val subtitles = CoroutineScope(currentCoroutineContext()).launch {
            try {
                DownloadSubtitles.prepare(transfer.item, destination.toURI().toString())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Subtitle preparation failed for $fileName", error)
            }
        }
        try {
            var lastProgressAt = 0L
            val onHeaders: (Long?, String?) -> Unit = { total, validator ->
                updateActive(transfer) { it.copy(validator = validator, item = it.item.copy(totalBytes = total)) }
            }
            val reportProgress: (Long, Long?) -> Unit = { bytes, total ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastProgressAt >= 1_000L || bytes == total) {
                    lastProgressAt = now
                    updateActive(transfer) {
                        it.copy(
                            retryCount = if (bytes > it.item.downloadedBytes) 0 else it.retryCount,
                            item = it.item.copy(downloadedBytes = bytes, totalBytes = total),
                        )
                    }?.let(onProgress)
                }
            }

            val exportFolder = transfer.exportTreeUri?.let { treeUri ->
                AndroidDownloadExport.writableFolder(treeUri).also {
                    if (it == null) Log.w(TAG, "Download location unavailable, keeping $fileName in app storage")
                }
            }
            val torrentSource = transfer.item.torrentSource
            val partialDocument = if (exportFolder != null && !destination.isFile && torrentSource == null &&
                !transfer.item.isClip && !transfer.item.isRecording
            ) {
                directPartial(transfer, exportFolder)
            } else null
            if (!isActive(transfer)) return@withLock false

            if (partialDocument != null) {
                transferAndroidDownload(
                    item = transfer.item,
                    sink = AndroidDownloadExport.sink(partialDocument),
                    validator = transfer.validator,
                    client = client,
                    onHeaders = onHeaders,
                    onProgress = reportProgress,
                )
                currentCoroutineContext().ensureActive()
                subtitles.join()
                updateActive(transfer) { current ->
                    val finalUri = AndroidDownloadExport.finalizePartial(partialDocument, fileName).toString()
                    runCatching { AndroidDownloadExport.moveSubtitles(destination, finalUri) }
                    val bytes = runCatching { AndroidDownloadExport.sink(finalUri).length() }
                        .getOrDefault(current.item.downloadedBytes)
                    current.copy(
                        partialDocumentUri = null,
                        item = current.item.copy(
                            status = DownloadStatus.Completed,
                            localFileUri = finalUri,
                            downloadedBytes = bytes,
                            totalBytes = bytes,
                            errorMessage = null,
                        ),
                    )
                }
                return@withLock false
            }

            val partialFile = File(directory, "$fileName.part")
            var clipResult: ClipTransferResult? = null
            var recordingResult: RecordingTransferResult? = null
            if (!destination.isFile && transfer.item.isRecording) {
                recordingResult = transferLiveRecording(
                    item = transfer.item,
                    partialFile = partialFile,
                    client = client,
                    shouldStop = {
                        // Stop requested, or the item was deleted
                        // mid-recording (execute then skips finalize).
                        store.get(fileName)?.let { current ->
                            current.generation != transfer.generation || current.stopRequested
                        } ?: true
                    },
                    onProgress = reportProgress,
                    onNotice = { notice ->
                        updateActive(transfer) { current ->
                            current.copy(item = current.item.copy(recordingNotice = notice))
                        }
                        DownloadsRepository.applyRecordingNoticeIfLoaded(transfer.item.id, notice)
                        notifyCurrent(fileName)
                    },
                )
            } else if (!destination.isFile && transfer.item.isClip) {
                clipResult = transferClipDownload(
                    item = transfer.item,
                    partialFile = partialFile,
                    client = client,
                    onProgress = reportProgress,
                )
            } else if (!destination.isFile && torrentSource != null) {
                transferTorrentDownload(
                    context = context,
                    item = transfer.item,
                    source = torrentSource,
                    directory = directory,
                    onHeaders = onHeaders,
                    onProgress = reportProgress,
                )
            } else if (!destination.isFile) {
                transferAndroidDownload(
                    item = transfer.item,
                    sink = FileDownloadSink(partialFile),
                    validator = transfer.validator,
                    client = client,
                    onHeaders = onHeaders,
                    onProgress = reportProgress,
                )
            }
            currentCoroutineContext().ensureActive()
            if (!isActive(transfer)) return@withLock false
            subtitles.join()
            if (!destination.isFile && !partialFile.renameTo(destination)) {
                throw IOException("Could not finalize the downloaded file")
            }
            val bytes = destination.length()
            // Trecho/gravacao: sonda a duracao real do arquivo antes da
            // exportacao apagar a copia local. O container concatenado
            // nao declara duracao; sem isto a barra do player fica 00:00.
            // Sonda fora da faixa esperada (PCR resetado no failover)
            // perde p/ a duracao que o item ja conhece.
            val probedDurationMs = if (transfer.item.isClip || transfer.item.isRecording) {
                probeRecordedMediaDurationMs(destination)
            } else {
                null
            }
            val mediaDurationMs = saneProbedDurationMs(
                probedMs = probedDurationMs,
                expectedMs = transfer.item.copy(
                    clipActualStartMs = clipResult?.actualStartMs
                        ?: transfer.item.clipActualStartMs,
                    clipActualEndMs = clipResult?.actualEndMs
                        ?: transfer.item.clipActualEndMs,
                    recordingEndedAtEpochMs = recordingResult?.endedAtEpochMs
                        ?: transfer.item.recordingEndedAtEpochMs,
                ).knownDurationMs,
            )
            val exportedUri = exportFolder?.let { AndroidDownloadExport.copyInto(it, destination).toString() }
            val completed = updateActive(transfer) { current ->
                if (exportedUri != null) {
                    AndroidDownloadExport.moveSubtitles(destination, exportedUri)
                    destination.delete()
                }
                current.copy(item = current.item.copy(
                    status = DownloadStatus.Completed,
                    localFileUri = exportedUri ?: destination.toURI().toString(),
                    downloadedBytes = bytes,
                    totalBytes = bytes,
                    errorMessage = null,
                    clipActualStartMs = clipResult?.actualStartMs ?: current.item.clipActualStartMs,
                    clipActualEndMs = clipResult?.actualEndMs ?: current.item.clipActualEndMs,
                    mediaDurationMs = mediaDurationMs ?: current.item.mediaDurationMs,
                    recordingEndedAtEpochMs = recordingResult?.endedAtEpochMs
                        ?: current.item.recordingEndedAtEpochMs,
                    recordingNotice = recordingResult?.notice ?: current.item.recordingNotice,
                ))
            }
            if (exportedUri != null && completed?.item?.localFileUri != exportedUri) {
                AndroidDownloadExport.delete(exportedUri)
            }
            if (recordingResult != null && completed != null) {
                DownloadsRepository.applyRecordingOutcomeIfLoaded(
                    downloadId = transfer.item.id,
                    endedAtEpochMs = recordingResult.endedAtEpochMs,
                    notice = recordingResult.notice,
                    mediaDurationMs = mediaDurationMs,
                )
            }
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!isActive(transfer)) return@withLock false
            val retry = !transfer.item.isRecording &&
                shouldRetryAndroidDownload(error, transfer.retryCount)
            if (retry) updateActive(transfer) { it.copy(retryCount = it.retryCount + 1) }
            else fail(transfer, error)
            retry
        } finally {
            subtitles.cancel()
            if (network != null) withContext(NonCancellable + Dispatchers.IO) { client.connectionPool.evictAll() }
        }
    }

    private fun directPartial(
        transfer: AndroidDownloadTransfer,
        folder: androidx.documentfile.provider.DocumentFile,
    ): String? {
        val current = store.get(transfer.item.fileName)?.takeIf { it.generation == transfer.generation }
            ?: return null
        if (!current.directWrite) return null
        current.partialDocumentUri?.takeIf(AndroidDownloadExport::exists)?.let { return it }
        if (File(directory, "${transfer.item.fileName}.part").isFile) return null
        val created = AndroidDownloadExport.createPartial(folder, transfer.item.fileName)
        val usable = created?.takeIf(AndroidDownloadExport::probeDirectWrite)
        if (created != null && usable == null) AndroidDownloadExport.delete(created.toString())
        val updated = updateActive(transfer) {
            it.copy(partialDocumentUri = usable?.toString(), directWrite = usable != null)
        }
        if (updated?.partialDocumentUri != usable?.toString()) {
            usable?.let { AndroidDownloadExport.delete(it.toString()) }
            return null
        }
        if (usable == null) Log.i(TAG, "Download location can't be written in place, staging ${transfer.item.fileName}")
        return usable?.toString()
    }

    fun isActive(transfer: AndroidDownloadTransfer): Boolean = store.get(transfer.item.fileName)?.let {
        it.generation == transfer.generation && it.item.status == DownloadStatus.Downloading
    } == true

    fun fail(transfer: AndroidDownloadTransfer, error: Exception) {
        updateActive(transfer) {
            it.copy(item = it.item.copy(
                status = DownloadStatus.Failed,
                errorMessage = error.message ?: "Download failed",
                recordingEndedAtEpochMs = if (it.item.isRecording) {
                    System.currentTimeMillis()
                } else {
                    it.item.recordingEndedAtEpochMs
                },
            ))
        }
    }

    fun notifyCurrent(fileName: String) {
        store.get(fileName)?.let { DownloadsLiveStatusPlatform.notifyTransfer(it.item) }
    }

    private fun updateActive(
        transfer: AndroidDownloadTransfer,
        update: (AndroidDownloadTransfer) -> AndroidDownloadTransfer,
    ): AndroidDownloadTransfer? = store.update(transfer.item.fileName, transfer.generation) {
        if (it.item.status == DownloadStatus.Downloading) {
            update(it).let { changed -> changed.copy(item = changed.item.copy(updatedAtEpochMs = System.currentTimeMillis())) }
        } else it
    }

    private fun lock(fileName: String): Mutex = locks.getOrPut(fileName) { Mutex() }
    private fun workName(transfer: AndroidDownloadTransfer) = "nuvio-download-${transfer.jobId}"

    companion object {
        const val FILE_NAME = "download_file_name"
        const val GENERATION = "download_generation"
        const val JOB_NAMESPACE = "nuvio-downloads"
        private const val TAG = "NuvioDownloads"
    }
}

/**
 * A probed clip/recording duration, unless it disagrees wildly with
 * what the item already knows (wall clock / clip range): a PCR reset
 * across a failover can report hours for a minute of media, and the
 * known duration is the honest fallback then.
 */
internal fun saneProbedDurationMs(probedMs: Long?, expectedMs: Long?): Long? {
    val probed = probedMs?.takeIf { it > 0L } ?: return null
    val expected = expectedMs?.takeIf { it > 0L } ?: return probed
    val toleranceMs = maxOf(expected / 2L, 60_000L)
    return probed.takeIf { kotlin.math.abs(it - expected) <= toleranceMs }
}

internal fun shouldRetryAndroidDownload(error: Exception, retries: Int): Boolean =
    retries < 4 && when (error) {
        is DownloadHttpException -> error.statusCode == 408 || error.statusCode == 429 || error.statusCode in 500..599
        is IOException -> true
        else -> false
    }
