package com.sodamusic.player.utils

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerMode
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.UIApplication
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

internal actual val hasNativeFilePickerImpl: Boolean = true

@OptIn(ExperimentalForeignApi::class)
private class IOSAudioDocumentPickerDelegate(
    private val onResult: (String?) -> Unit
) : platform.darwin.NSObject(), UIDocumentPickerDelegateProtocol {

    override fun documentPicker(
        controller: UIDocumentPickerViewController,
        didPickDocumentsAtURLs: List<*>
    ) {
        val sourceUrl = didPickDocumentsAtURLs.firstOrNull() as? NSURL
        onResult(sourceUrl?.let { importIntoAppSandbox(it) })
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
        onResult(null)
    }
}

private var activeDelegate: IOSAudioDocumentPickerDelegate? = null

private fun topViewController(): UIViewController? {
    val app = UIApplication.sharedApplication
    val scene = app.connectedScenes.firstOrNull() as? UIWindowScene
    val root = scene?.windows?.firstOrNull { (it as? UIWindow)?.isKeyWindow() == true }
        ?.let { it as? UIWindow }
        ?.rootViewController
        ?: app.keyWindow?.rootViewController
    var top = root
    while (top?.presentedViewController != null) {
        top = top?.presentedViewController
    }
    return top
}

@OptIn(ExperimentalForeignApi::class)
private fun importIntoAppSandbox(sourceUrl: NSURL): String? {
    val fileManager = NSFileManager.defaultManager
    val accessible = sourceUrl.startAccessingSecurityScopedResource()
    try {
        val docsDir = "${NSHomeDirectory()}/Documents"
        if (!fileManager.fileExistsAtPath(docsDir)) {
            fileManager.createDirectoryAtPath(docsDir, withIntermediateDirectories = true, attributes = null, error = null)
        }
        val sourceName = sourceUrl.lastPathComponent ?: "audio_${kotlin.random.Random.nextInt(100000)}"
        var destinationPath = "$docsDir/$sourceName"
        if (fileManager.fileExistsAtPath(destinationPath)) {
            val stem = sourceName.substringBeforeLast('.', sourceName)
            val ext = sourceName.substringAfterLast('.', "")
            val suffix = kotlin.random.Random.nextInt(100000)
            val renamed = if (ext.isBlank()) "$stem-$suffix" else "$stem-$suffix.$ext"
            destinationPath = "$docsDir/$renamed"
        }
        val destinationUrl = NSURL.fileURLWithPath(destinationPath)
        if (!fileManager.copyItemAtURL(sourceUrl, toURL = destinationUrl, error = null)) {
            return null
        }
        return destinationPath
    } finally {
        if (accessible) sourceUrl.stopAccessingSecurityScopedResource()
    }
}

internal actual suspend fun openAudioFilePickerImpl(): String? = suspendCancellableCoroutine { continuation ->
    dispatch_async(dispatch_get_main_queue()) {
        val presenter = topViewController()
        if (presenter == null) {
            continuation.resume(null)
            return@dispatch_async
        }
        val delegate = IOSAudioDocumentPickerDelegate { path ->
            if (continuation.isActive) continuation.resume(path)
            activeDelegate = null
        }
        activeDelegate = delegate
        val picker = UIDocumentPickerViewController(
            documentTypes = listOf("public.audio"),
            inMode = UIDocumentPickerMode.UIDocumentPickerModeImport
        )
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }
}
