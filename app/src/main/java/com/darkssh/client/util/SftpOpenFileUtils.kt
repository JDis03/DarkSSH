package com.darkssh.client.util

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import java.util.Locale

internal object SftpOpenFileUtils {
    private const val DEFAULT_FILE_NAME = "remote-file"
    private const val DEFAULT_MIME_TYPE = "application/octet-stream"
    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val OPEN_CACHE_MAX_AGE_MILLIS = 24L * 60L * 60L * 1000L

    private val textMimeTypes =
        mapOf(
            "md" to "text/markdown",
            "markdown" to "text/markdown",
            "txt" to "text/plain",
            "log" to "text/plain",
            "conf" to "text/plain",
            "ini" to "text/plain",
            "sh" to "text/plain",
            "kt" to "text/plain",
            "java" to "text/plain",
            "py" to "text/plain",
            "js" to "text/plain",
            "ts" to "text/plain",
            "css" to "text/plain",
            "sql" to "text/plain",
            "toml" to "text/plain",
            "yaml" to "text/plain",
            "yml" to "text/plain",
            "json" to "application/json",
            "xml" to "application/xml",
            "csv" to "text/csv",
        )

    /** The only type Android's own installer accepts; never left to the platform table. */
    private val installerMimeTypes = mapOf("apk" to APK_MIME_TYPE)

    fun safeCacheFileName(fileName: String): String {
        val leafName = fileName.substringAfterLast('/').substringAfterLast('\\')
        val sanitized =
            leafName.map { character ->
                if (character == '\u0000' || character.isISOControl()) '_' else character
            }.joinToString("")

        return sanitized.takeUnless { it.isBlank() || it == "." || it == ".." } ?: DEFAULT_FILE_NAME
    }

    fun mimeTypeForFileName(
        fileName: String,
        platformMimeType: (String) -> String? = { extension ->
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        },
    ): String {
        val extension = extensionOf(fileName)

        return textMimeTypes[extension]
            ?: installerMimeTypes[extension]
            ?: extension.takeIf { it.isNotEmpty() }?.let(platformMimeType)
            ?: DEFAULT_MIME_TYPE
    }

    /**
     * MIME type for a file saved to the public Downloads collection.
     *
     * MediaStore appends its own extension when the type and the extension disagree
     * ("run.sh" stored as text/plain becomes "run.sh.txt"), so only the type the platform
     * itself gives to that extension is used, never [textMimeTypes].
     */
    fun downloadMimeType(
        fileName: String,
        platformMimeType: (String) -> String? = { extension ->
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        },
    ): String =
        extensionOf(fileName).takeIf { it.isNotEmpty() }?.let(platformMimeType) ?: DEFAULT_MIME_TYPE

    fun isApk(fileName: String): Boolean = extensionOf(fileName) in installerMimeTypes

    /**
     * True when Android will first ask the user to allow installs from DarkSSH.
     *
     * Android stops the app's process when that switch is turned on, which drops every open
     * SSH session, so the user must be told before the installer asks.
     */
    fun needsInstallConsent(
        context: Context,
        fileName: String,
    ): Boolean =
        isApk(fileName) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()

    /**
     * Intent that opens a downloaded file. An APK goes straight to the installer; anything
     * else goes through the "Open with" chooser.
     */
    fun openIntent(
        uri: Uri,
        fileName: String,
    ): Intent {
        val viewIntent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeTypeForFileName(fileName))
                clipData = ClipData.newRawUri(fileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        return if (isApk(fileName)) viewIntent else Intent.createChooser(viewIntent, "Open with")
    }

    private fun extensionOf(fileName: String): String {
        val leafName = safeCacheFileName(fileName)
        val lastDot = leafName.lastIndexOf('.')
        return if (lastDot > 0 && lastDot < leafName.lastIndex) {
            leafName.substring(lastDot + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
    }

    fun pruneExpiredCacheEntries(
        cacheDirectory: java.io.File,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val expirationTime = nowMillis - OPEN_CACHE_MAX_AGE_MILLIS
        cacheDirectory.listFiles()
            ?.filter { entry -> entry.lastModified() < expirationTime }
            ?.forEach { entry -> entry.deleteRecursively() }
    }
}
