@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nuvio.app.features.downloads

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIViewController
import platform.UIKit.popoverPresentationController

@Composable
internal actual fun rememberDownloadExportLauncher(
    onExported: () -> Unit,
    onFailed: () -> Unit,
): DownloadExportLauncher {
    val currentOnExported by rememberUpdatedState(onExported)
    val currentOnFailed by rememberUpdatedState(onFailed)

    return remember {
        DownloadExportLauncher(
            // iOS has no CreateDocument: the share sheet's "Save to Files"
            // is the export, so both actions present the same sheet.
            launchExport = { item ->
                if (!presentDownloadSheet(item) { completed ->
                        if (completed) currentOnExported()
                    }
                ) {
                    currentOnFailed()
                }
            },
            launchShare = { item ->
                if (!presentDownloadSheet(item, onCompleted = null)) {
                    currentOnFailed()
                }
            },
        )
    }
}

private fun presentDownloadSheet(
    item: DownloadItem,
    onCompleted: ((completed: Boolean) -> Unit)?,
): Boolean {
    if (!item.isExportable) return false
    val presenter = downloadExportTopViewController() ?: return false
    val sourcePath = item.localFileUri?.toDownloadPath() ?: return false
    if (!NSFileManager.defaultManager.fileExistsAtPath(sourcePath)) return false

    // Present under the clean export name, not the internal "_<id>" name:
    // a hard link in the temporary directory costs no copy.
    val exportName = item.exportFileName()
    val namedPath = NSTemporaryDirectory().trimEnd('/') + "/" + exportName
    NSFileManager.defaultManager.removeItemAtPath(namedPath, null)
    val linked = NSFileManager.defaultManager.linkItemAtPath(sourcePath, namedPath, null)
    val fileUrl = NSURL.fileURLWithPath(if (linked) namedPath else sourcePath)

    val sheet = UIActivityViewController(
        activityItems = listOf(fileUrl),
        applicationActivities = null,
    )
    if (onCompleted != null) {
        sheet.completionWithItemsHandler = { _, completed, _, _ ->
            onCompleted(completed)
        }
    }
    sheet.popoverPresentationController?.let { popover ->
        popover.sourceView = presenter.view
        popover.sourceRect = presenter.view.bounds.useContents {
            CGRectMake(size.width / 2.0, size.height / 2.0, 1.0, 1.0)
        }
        popover.permittedArrowDirections = 0uL
    }
    presenter.presentViewController(sheet, animated = true, completion = null)
    return true
}

private fun String.toDownloadPath(): String? {
    val value = trim()
    if (value.isBlank()) return null
    if (value.startsWith("file:")) {
        return NSURL(string = value).path ?: value.removePrefix("file://")
    }
    return value
}

private fun downloadExportTopViewController(): UIViewController? {
    var controller = UIApplication.sharedApplication.keyWindow?.rootViewController
    while (controller?.presentedViewController != null) {
        controller = controller.presentedViewController
    }
    return controller
}
