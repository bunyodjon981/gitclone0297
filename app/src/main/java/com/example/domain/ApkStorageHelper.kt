package com.example.domain

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

data class ExtractedBuildResult(
    val fileName: String,
    val localFile: File,
    val downloadsUri: String?,
    val sizeBytes: Long,
    val wasExtractedFromZip: Boolean,
    val artifactType: String,
    val mimeType: String
)

object ApkStorageHelper {

    private val primaryDeliverableExtensions = listOf(
        ".apk", ".exe", ".msi", ".aab", ".dmg", ".appimage", ".deb", ".rpm", ".jar"
    )

    private val auxiliaryExtensions = setOf(
        ".pdb", ".txt", ".md", ".log", ".sha256", ".sha1", ".asc", ".sig", ".yml", ".yaml", ".blockmap"
    )

    private val runtimeLibraryExtensions = setOf(
        ".dll", ".so", ".dylib", ".pak", ".dat", ".node", ".ocx"
    )

    /**
     * Memory-safe disk-to-disk processor for downloaded GitHub artifacts (handles 100 MB - multi-GB files).
     * Automatically unwraps APK/EXE/MSI/AAB/JAR even when nested inside ZIP archives.
     */
    suspend fun processDownloadedFileAndSave(
        context: Context,
        sourceFile: File,
        preferredBaseName: String,
        directAssetName: String? = null,
        onLog: (String) -> Unit
    ): ExtractedBuildResult = withContext(Dispatchers.IO) {
        val safeBase = preferredBaseName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
            .ifBlank { "build_output" }

        val buildsDir = File(context.filesDir, "apks").apply { mkdirs() }
        val extractTempDir = File(context.cacheDir, "forge_extract_${System.currentTimeMillis()}").apply {
            mkdirs()
        }

        try {
            var wasZip = false
            val targetPair: Pair<String, File> = if (isZipFile(sourceFile)) {
                val extracted = extractBestArtifactFromZipFile(
                    zipFile = sourceFile,
                    extractTempDir = extractTempDir,
                    fallbackBase = safeBase,
                    onLog = onLog
                )
                if (extracted != null) {
                    wasZip = true
                    extracted
                } else {
                    val archiveName = directAssetName?.takeIf { it.endsWith(".zip", true) }
                        ?: "${safeBase}-build.zip"
                    onLog("Arxiv ichida ko'p faylli paket aniqlandi — '$archiveName' sifatida saqlanmoqda.")
                    archiveName to sourceFile
                }
            } else {
                val name = directAssetName?.takeIf { it.isNotBlank() } ?: "${safeBase}-build.bin"
                name to sourceFile
            }

            val finalName = targetPair.first
            val artifactType = detectArtifactType(finalName)
            val mimeType = mimeTypeForFileName(finalName)

            val uniqueDiskName = "${System.currentTimeMillis()}_$finalName"
            val localFile = File(buildsDir, uniqueDiskName)
            copyFileStream(targetPair.second, localFile)

            val downloadsUri = saveFileToPublicDownloads(context, finalName, localFile, mimeType)

            ExtractedBuildResult(
                fileName = finalName,
                localFile = localFile,
                downloadsUri = downloadsUri,
                sizeBytes = localFile.length(),
                wasExtractedFromZip = wasZip,
                artifactType = artifactType,
                mimeType = mimeType
            )
        } finally {
            runCatching { extractTempDir.deleteRecursively() }
        }
    }

    suspend fun saveIconBytes(
        context: Context,
        iconBytes: ByteArray?,
        prefix: String
    ): String? = withContext(Dispatchers.IO) {
        if (iconBytes == null || iconBytes.isEmpty()) return@withContext null
        val iconsDir = File(context.filesDir, "icons").apply { mkdirs() }
        val safePrefix = prefix.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "icon" }
        val iconFile = File(iconsDir, "${safePrefix}_${System.currentTimeMillis()}.png")
        iconFile.writeBytes(iconBytes)
        iconFile.absolutePath
    }

    suspend fun saveFileToPublicDownloads(
        context: Context,
        fileName: String,
        sourceFile: File,
        mimeType: String = mimeTypeForFileName(fileName)
    ): String? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/APKForge")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching null
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri.toString()
            }.getOrNull()
        } else {
            null
        }
    }

    suspend fun copyLocalFileToUri(
        context: Context,
        localFilePath: String,
        targetUri: Uri
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(localFilePath)
            if (!file.exists()) return@runCatching false
            context.contentResolver.openOutputStream(targetUri)?.use { out ->
                file.inputStream().use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } != null
        }.getOrDefault(false)
    }

    fun buildShareFileIntent(context: Context, localFilePath: String, displayName: String): Intent? {
        val file = File(localFilePath)
        if (!file.exists()) return null
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeTypeForFileName(displayName)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, displayName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun detectArtifactType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "apk" -> "APK"
            "aab" -> "AAB"
            "exe" -> "EXE"
            "msi" -> "MSI"
            "jar" -> "JAR"
            "dmg" -> "DMG"
            "deb" -> "DEB"
            "appimage" -> "APPIMAGE"
            "zip" -> "ZIP"
            else -> ext.uppercase(Locale.US).ifBlank { "FILE" }
        }
    }

    fun mimeTypeForFileName(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "apk" -> "application/vnd.android.package-archive"
            "exe" -> "application/vnd.microsoft.portable-executable"
            "msi" -> "application/x-msi"
            "jar" -> "application/java-archive"
            "zip" -> "application/zip"
            "pdf" -> "application/pdf"
            "deb" -> "application/vnd.debian.binary-package"
            else -> "application/octet-stream"
        }
    }

    private fun isZipHeader(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte()
    }

    private fun isZipFile(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        return runCatching {
            val header = ByteArray(4)
            FileInputStream(file).use { it.read(header) }
            isZipHeader(header)
        }.getOrDefault(false)
    }

    private fun copyFileStream(src: File, dst: File) {
        if (src.absolutePath == dst.absolutePath) return
        FileInputStream(src).use { input ->
            FileOutputStream(dst).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
    }

    private fun extractBestArtifactFromZipFile(
        zipFile: File,
        extractTempDir: File,
        fallbackBase: String,
        depth: Int = 0,
        onLog: (String) -> Unit = {}
    ): Pair<String, File>? {
        if (depth > 3) return null
        val extractedFiles = mutableListOf<Pair<String, File>>()
        val nestedZips = mutableListOf<Pair<String, File>>()
        val buffer = ByteArray(64 * 1024)
        var index = 0

        val levelDir = File(extractTempDir, "lvl_$depth").apply { mkdirs() }

        ZipInputStream(FileInputStream(zipFile).buffered(64 * 1024)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name.replace('\\', '/').substringAfterLast('/')
                if (!entry.isDirectory && entryName.isNotBlank()) {
                    val safeName = entryName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val outFile = File(levelDir, "${index++}_$safeName")
                    FileOutputStream(outFile).buffered(64 * 1024).use { fos ->
                        var read = zis.read(buffer)
                        while (read != -1) {
                            fos.write(buffer, 0, read)
                            read = zis.read(buffer)
                        }
                    }
                    if (entryName.endsWith(".zip", ignoreCase = true) ||
                        (isZipFile(outFile) &&
                            !entryName.endsWith(".apk", true) &&
                            !entryName.endsWith(".aab", true) &&
                            !entryName.endsWith(".jar", true))
                    ) {
                        nestedZips.add(entryName to outFile)
                    } else {
                        extractedFiles.add(entryName to outFile)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val hasRuntimeLibs = extractedFiles.any { (name, _) ->
            runtimeLibraryExtensions.any { name.endsWith(it, ignoreCase = true) }
        }

        val apkCandidates = extractedFiles.filter { (name, _) -> name.endsWith(".apk", ignoreCase = true) }
        if (apkCandidates.isNotEmpty()) {
            val chosen = apkCandidates.firstOrNull { it.first.contains("debug", true) }
                ?: apkCandidates.first()
            val cleanName = if (chosen.first.equals("app-debug.apk", ignoreCase = true)) {
                "${fallbackBase}-debug.apk"
            } else {
                chosen.first
            }
            onLog("Arxiv ichidan APK topildi va ajratib olindi: $cleanName")
            return cleanName to chosen.second
        }

        val deliverableCandidates = extractedFiles.filter { (name, _) ->
            primaryDeliverableExtensions.any { ext -> name.endsWith(ext, ignoreCase = true) }
        }
        if (deliverableCandidates.isNotEmpty()) {
            val installerExe = deliverableCandidates.firstOrNull { (name, _) ->
                name.endsWith(".exe", true) &&
                    (name.contains("setup", true) || name.contains("installer", true) || name.contains("portable", true))
            }
            if (installerExe != null) {
                onLog("Arxiv ichidan o'rnatuvchi fayl ajratib olindi: ${installerExe.first}")
                return installerExe
            }

            if (!hasRuntimeLibs) {
                val chosen = deliverableCandidates
                    .filterNot { (name, _) ->
                        name.startsWith("unins", true) || name.startsWith("elevate", true)
                    }
                    .maxByOrNull { (_, f) -> f.length() }
                    ?: deliverableCandidates.first()
                onLog("Arxiv ichidan tayyor fayl ajratib olindi: ${chosen.first}")
                return chosen
            } else {
                return null
            }
        }

        val meaningfulFiles = extractedFiles.filterNot { (name, _) ->
            auxiliaryExtensions.any { ext -> name.endsWith(ext, ignoreCase = true) }
        }
        if (meaningfulFiles.size == 1 && nestedZips.isEmpty()) {
            val single = meaningfulFiles.first()
            onLog("Arxiv ichidan tayyor fayl olindi: ${single.first}")
            return single
        }

        for ((_, nestedFile) in nestedZips) {
            val found = extractBestArtifactFromZipFile(nestedFile, extractTempDir, fallbackBase, depth + 1, onLog)
            if (found != null) return found
        }

        return null
    }

    internal fun extractBestArtifactFromZipBytes(
        zipBytes: ByteArray,
        fallbackBase: String,
        depth: Int = 0,
        onLog: (String) -> Unit = {}
    ): Pair<String, ByteArray>? {
        if (depth > 3) return null

        val files = mutableListOf<Pair<String, ByteArray>>()
        val nestedZips = mutableListOf<Pair<String, ByteArray>>()

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name.replace('\\', '/').substringAfterLast('/')
                if (!entry.isDirectory && entryName.isNotBlank()) {
                    val data = readAllBytes(zis)
                    if (entryName.endsWith(".zip", ignoreCase = true) ||
                        (isZipHeader(data) && !entryName.endsWith(".apk", true) &&
                            !entryName.endsWith(".aab", true) &&
                            !entryName.endsWith(".jar", true))
                    ) {
                        nestedZips.add(entryName to data)
                    } else {
                        files.add(entryName to data)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val hasRuntimeLibs = files.any { (name, _) ->
            runtimeLibraryExtensions.any { name.endsWith(it, ignoreCase = true) }
        }

        val apkCandidates = files.filter { (name, _) -> name.endsWith(".apk", ignoreCase = true) }
        if (apkCandidates.isNotEmpty()) {
            val chosen = apkCandidates.firstOrNull { it.first.contains("debug", true) }
                ?: apkCandidates.first()
            val cleanName = if (chosen.first.equals("app-debug.apk", ignoreCase = true)) {
                "${fallbackBase}-debug.apk"
            } else {
                chosen.first
            }
            onLog("Arxiv ichidan APK topildi va ajratib olindi: $cleanName")
            return cleanName to chosen.second
        }

        val deliverableCandidates = files.filter { (name, _) ->
            primaryDeliverableExtensions.any { ext -> name.endsWith(ext, ignoreCase = true) }
        }

        if (deliverableCandidates.isNotEmpty()) {
            val installerExe = deliverableCandidates.firstOrNull { (name, _) ->
                name.endsWith(".exe", true) &&
                    (name.contains("setup", true) || name.contains("installer", true) || name.contains("portable", true))
            }
            if (installerExe != null) {
                onLog("Arxiv ichidan o'rnatuvchi fayl ajratib olindi: ${installerExe.first}")
                return installerExe
            }

            if (!hasRuntimeLibs) {
                val chosen = deliverableCandidates
                    .filterNot { (name, _) ->
                        name.startsWith("unins", true) || name.startsWith("elevate", true)
                    }
                    .maxByOrNull { (_, bytes) -> bytes.size }
                    ?: deliverableCandidates.first()
                onLog("Arxiv ichidan tayyor fayl ajratib olindi: ${chosen.first}")
                return chosen
            } else {
                return null
            }
        }

        val meaningfulFiles = files.filterNot { (name, _) ->
            auxiliaryExtensions.any { ext -> name.endsWith(ext, ignoreCase = true) }
        }
        if (meaningfulFiles.size == 1 && nestedZips.isEmpty()) {
            val single = meaningfulFiles.first()
            onLog("Arxiv ichidan tayyor fayl olindi: ${single.first}")
            return single
        }

        for ((_, nestedBytes) in nestedZips) {
            val found = extractBestArtifactFromZipBytes(nestedBytes, fallbackBase, depth + 1, onLog)
            if (found != null) return found
        }

        return null
    }

    private fun readAllBytes(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var read = input.read(buf)
        while (read != -1) {
            out.write(buf, 0, read)
            read = input.read(buf)
        }
        return out.toByteArray()
    }
}
