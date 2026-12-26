package com.nuvio.app.features.downloads

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "NuvioDownloadExport"

@Composable
internal actual fun rememberDownloadExportLauncher(
    onExported: () -> Unit,
    onFailed: () -> Unit,
): DownloadExportLauncher {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val currentOnExported by rememberUpdatedState(onExported)
    val currentOnFailed by rememberUpdatedState(onFailed)
    val pendingItem = remember { mutableStateOf<DownloadItem?>(null) }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val item = pendingItem.value
        pendingItem.value = null
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val targetUri = result.data?.data
        if (item == null || targetUri == null) {
            currentOnFailed()
            return@rememberLauncherForActivityResult
        }
        coroutineScope.launch {
            val copied = runCatching {
                copyDownloadToDocument(context, item, targetUri)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Export copy failed", error)
                runCatching {
                    DocumentsContract.deleteDocument(context.contentResolver, targetUri)
                }
            }.isSuccess
            if (copied) currentOnExported() else currentOnFailed()
        }
    }

    return remember(createDocumentLauncher) {
        DownloadExportLauncher(
            launchExport = launchExport@{ item ->
                if (!item.isExportable || !downloadFileExists(context, item)) {
                    currentOnFailed()
                    return@launchExport
                }
                pendingItem.value = item
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = item.exportMimeType()
                    putExtra(Intent.EXTRA_TITLE, item.exportFileName())
                }
                runCatching { createDocumentLauncher.launch(intent) }.onFailure { error ->
                    Log.w(TAG, "No document creator available", error)
                    pendingItem.value = null
                    currentOnFailed()
                }
            },
            launchShare = launchShare@{ item ->
                if (!item.isExportable) {
                    currentOnFailed()
                    return@launchShare
                }
                val shared = runCatching { shareDownload(context, item) }
                    .onFailure { error -> Log.w(TAG, "Share failed", error) }
                    .getOrDefault(false)
                if (!shared) currentOnFailed()
            },
        )
    }
}

/** The saved file, wherever it lives: app storage or the SAF folder the person picked. */
private fun downloadFileExists(context: Context, item: DownloadItem): Boolean {
    val localFileUri = item.localFileUri?.takeIf { it.isNotBlank() } ?: return false
    if (AndroidDownloadExport.isContentUri(localFileUri)) {
        return AndroidDownloadExport.exists(localFileUri)
    }
    return localFileUri.toDownloadFileOrNull()?.isFile == true
}

private suspend fun copyDownloadToDocument(context: Context, item: DownloadItem, targetUri: Uri) {
    val localFileUri = item.localFileUri?.takeIf { it.isNotBlank() }
        ?: throw IOException("Download has no file to export")
    withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val input = if (AndroidDownloadExport.isContentUri(localFileUri)) {
            resolver.openInputStream(Uri.parse(localFileUri))
        } else {
            localFileUri.toDownloadFileOrNull()?.takeIf { it.isFile }?.inputStream()
        } ?: throw IOException("Downloaded file is not readable")
        val output = runCatching { resolver.openOutputStream(targetUri, "wt") }.getOrNull()
            ?: resolver.openOutputStream(targetUri)
            ?: throw IOException("Could not open the export destination")
        var copiedBytes = 0L
        output.use { out ->
            input.use { source ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val size = source.read(buffer)
                    if (size == -1) break
                    out.write(buffer, 0, size)
                    copiedBytes += size
                }
                out.flush()
            }
        }
        val expectedBytes = item.totalBytes?.takeIf { it > 0L }
            ?: item.downloadedBytes.takeIf { it > 0L }
        if (expectedBytes != null && copiedBytes != expectedBytes) {
            throw IOException("Export copy was incomplete")
        }
    }
}

private fun shareDownload(context: Context, item: DownloadItem): Boolean {
    val localFileUri = item.localFileUri?.takeIf { it.isNotBlank() } ?: return false
    val exportName = item.exportFileName()
    val streamUri = if (AndroidDownloadExport.isContentUri(localFileUri)) {
        // Already in a folder the person picked; share that document as-is.
        Uri.parse(localFileUri).takeIf { AndroidDownloadExport.exists(localFileUri) }
            ?: return false
    } else {
        val file = localFileUri.toDownloadFileOrNull()?.takeIf { it.isFile } ?: return false
        // Share under the clean export name, not the internal "_<id>" name:
        // a hard link in the cache costs no copy, however large the file.
        val namedFile = namedShareFile(context, file, exportName) ?: file
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", namedFile)
    }
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = item.exportMimeType()
        putExtra(Intent.EXTRA_STREAM, streamUri)
        putExtra(Intent.EXTRA_SUBJECT, exportName.substringBeforeLast('.'))
        putExtra(Intent.EXTRA_TITLE, exportName)
        clipData = ClipData.newUri(context.contentResolver, exportName, streamUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(sendIntent, exportName).apply {
        clipData = sendIntent.clipData
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(chooser)
    return true
}

/**
 * A same-filesystem hard link named [exportName] under cacheDir/shared
 * (declared in file_paths.xml), or null when linking is not possible and
 * the caller should share the original file instead.
 */
private fun namedShareFile(context: Context, source: File, exportName: String): File? {
    val sharedDir = File(context.cacheDir, "shared").apply { mkdirs() }
    val named = File(sharedDir, exportName)
    if (named.exists()) {
        val sameFile = runCatching {
            Os.stat(named.absolutePath).st_ino == Os.stat(source.absolutePath).st_ino
        }.getOrDefault(false)
        if (sameFile) return named
        if (!named.delete()) return null
    }
    return runCatching {
        Os.link(source.absolutePath, named.absolutePath)
        named
    }.getOrNull()
}

private fun String.toDownloadFileOrNull(): File? = runCatching {
    if (startsWith("file:")) File(URI(this)) else File(this)
}.getOrNull()
