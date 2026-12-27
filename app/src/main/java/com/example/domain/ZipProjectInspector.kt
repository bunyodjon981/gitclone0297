package com.example.domain

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.model.ProjectBuildType
import com.example.data.model.SelectedUploadItemInfo
import com.example.data.model.TargetOverride
import com.example.data.model.UploadSourceItem
import com.example.data.model.ZipProjectSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

data class ZipMetaEntry(
    val relativePath: String,
    val sizeBytes: Long,
    val textSnippet: String? = null
)

object ZipProjectInspector {

    const val GITHUB_BLOB_SAFE_LIMIT_BYTES: Long = 95L * 1024L * 1024L // 95 MB (GitHub hard limit is 100 MB)

    private val ignoredPrefixes = listOf(
        ".git/",
        ".gradle/",
        ".idea/",
        "build/",
        "app/build/",
        "__MACOSX/",
        ".kotlin/",
        "node_modules/",
        ".venv/",
        "venv/",
        "__pycache__/",
        ".pytest_cache/",
        "target/",
        "bin/",
        "obj/"
    )

    private val ignoredExactFiles = setOf(
        ".DS_Store",
        "Thumbs.db",
        "local.properties"
    )

    fun clearOldStagingDirs(context: Context) {
        runCatching {
            val root = File(context.cacheDir, "forge_staging")
            if (root.exists()) {
                root.deleteRecursively()
            }
        }
    }

    fun queryUriInfo(context: Context, uri: Uri): SelectedUploadItemInfo {
        var displayName: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx != -1) displayName = cursor.getString(nameIdx)
                    if (sizeIdx != -1 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        val finalName = displayName?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "file"
        val isZip = finalName.endsWith(".zip", ignoreCase = true)
        return SelectedUploadItemInfo(
            uri = uri,
            displayName = finalName,
            sizeBytes = if (size >= 0L) size else 0L,
            isZip = isZip
        )
    }

    /**
     * Streams a ZIP file directly onto disk in [context.cacheDir/forge_staging]
     * using a tiny 32 KB buffer, so even 180 MB - 5 GB ZIPs never cause OutOfMemoryError.
     */
    suspend fun inspectZipToDisk(
        context: Context,
        uri: Uri,
        fallbackRepoName: String,
        targetOverride: TargetOverride = TargetOverride.AUTO
    ): ZipProjectSummary = withContext(Dispatchers.IO) {
        clearOldStagingDirs(context)
        val fileName = queryUriInfo(context, uri).displayName
        val stagingRoot = File(context.cacheDir, "forge_staging/job_${System.currentTimeMillis()}").apply {
            mkdirs()
        }

        val rawExtracted = mutableListOf<Pair<String, File>>()
        val buffer = ByteArray(32 * 1024)
        var totalSize = 0L

        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            ZipInputStream(inputStream.buffered(32 * 1024)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val rawPath = sanitizeEntryPath(entry.name)
                    if (!entry.isDirectory && rawPath.isNotBlank()) {
                        val fileOnly = rawPath.substringAfterLast('/')
                        val preSkip = fileOnly in ignoredExactFiles ||
                            ignoredPrefixes.any { prefix ->
                                rawPath.startsWith(prefix) || rawPath.contains("/$prefix")
                            }
                        if (!preSkip) {
                            val destFile = resolveSafeChildFile(stagingRoot, rawPath)
                            if (destFile != null) {
                                destFile.parentFile?.mkdirs()
                                var entryBytes = 0L
                                FileOutputStream(destFile).buffered(32 * 1024).use { fos ->
                                    var read = zis.read(buffer)
                                    while (read != -1) {
                                        fos.write(buffer, 0, read)
                                        entryBytes += read
                                        read = zis.read(buffer)
                                    }
                                }
                                totalSize += entryBytes
                                rawExtracted.add(rawPath to destFile)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } ?: throw IllegalStateException("ZIP faylini ochib bo'lmadi.")

        if (rawExtracted.isEmpty()) {
            throw IllegalArgumentException("Tanlangan ZIP fayli bo'sh yoki ichida loyiha fayllari topilmadi.")
        }

        // Determine if all entries share a single top-level directory
        val firstSegments = rawExtracted.mapNotNull { (path, _) ->
            val idx = path.indexOf('/')
            if (idx > 0) path.substring(0, idx) else null
        }.distinct()
        val allHaveSameRootFolder = rawExtracted.all { (path, _) -> path.contains('/') } && firstSegments.size == 1
        val strippedRoot = if (allHaveSameRootFolder) firstSegments.first() else null

        val stagedEntries = rawExtracted.mapNotNull { (rawPath, file) ->
            val normalizedPath = if (strippedRoot != null) {
                rawPath.removePrefix("$strippedRoot/")
            } else {
                rawPath
            }.trimStart('/')
            if (normalizedPath.isBlank()) return@mapNotNull null

            val fileOnly = normalizedPath.substringAfterLast('/')
            val shouldSkip = fileOnly in ignoredExactFiles ||
                ignoredPrefixes.any { prefix ->
                    normalizedPath.startsWith(prefix) || normalizedPath.contains("/$prefix")
                }
            if (shouldSkip) {
                file.delete()
                null
            } else {
                UploadSourceItem.DiskFile(
                    relativePath = normalizedPath,
                    file = file,
                    sizeBytes = file.length(),
                    isExecutable = normalizedPath == "gradlew" || normalizedPath.endsWith(".sh")
                )
            }
        }

        if (stagedEntries.isEmpty()) {
            throw IllegalArgumentException("ZIP ichida yuklash uchun loyiha fayllari topilmadi.")
        }

        val existingWorkflow = stagedEntries.firstOrNull {
            it.relativePath.startsWith(".github/workflows/") &&
                (it.relativePath.endsWith(".yml") || it.relativePath.endsWith(".yaml"))
        }
        val existingWorkflowText = existingWorkflow?.let { readFileUtf8Safe(it.file) }.orEmpty()
        val isAndroidProjectWithBrokenWorkflow = existingWorkflow != null &&
            stagedEntries.any {
                it.relativePath == "app/build.gradle.kts" || it.relativePath == "app/build.gradle"
            } &&
            (existingWorkflowText.contains("assembleDebug", ignoreCase = true) ||
                existingWorkflowText.contains("gradlew", ignoreCase = true)) &&
            (
                (!existingWorkflowText.contains("debug.keystore", ignoreCase = true) &&
                    !existingWorkflowText.contains("keytool", ignoreCase = true)) ||
                    !existingWorkflowText.contains("upload-artifact", ignoreCase = true)
                )
        val hasExistingWorkflow = existingWorkflow != null &&
            targetOverride == TargetOverride.AUTO &&
            !isAndroidProjectWithBrokenWorkflow

        val hasWrapperJar = stagedEntries.any { it.relativePath == "gradle/wrapper/gradle-wrapper.jar" } &&
            stagedEntries.any { it.relativePath == "gradlew" }

        val metaEntries = stagedEntries.map { entry ->
            val isTextInspectable = entry.sizeBytes <= 256L * 1024L && isConfigTextFile(entry.relativePath)
            ZipMetaEntry(
                relativePath = entry.relativePath,
                sizeBytes = entry.sizeBytes,
                textSnippet = if (isTextInspectable) readFileUtf8Safe(entry.file) else null
            )
        }

        val gradleVersion = detectGradleVersion(metaEntries)
        val appName = detectAppName(metaEntries, fallbackRepoName.ifBlank { fileName.removeSuffix(".zip") })
        val packageName = detectPackageName(metaEntries)
        val iconBytes = extractProjectIconBytes(stagedEntries)

        val buildType = if (hasExistingWorkflow) {
            ProjectBuildType.CUSTOM_WORKFLOW
        } else {
            detectProjectBuildType(metaEntries, targetOverride)
        }

        val workflowFileName = if (existingWorkflow != null && hasExistingWorkflow) {
            existingWorkflow.relativePath.substringAfterLast('/')
        } else {
            buildType.workflowFileName
        }

        val finalEntries: List<UploadSourceItem.DiskFile> = if (hasExistingWorkflow) {
            stagedEntries
        } else {
            val workflowYaml = generateWorkflowYaml(
                buildType = buildType,
                metaEntries = metaEntries,
                appName = appName,
                gradleVersion = gradleVersion ?: "8.11.1",
                preferWrapper = hasWrapperJar
            )
            val filtered = stagedEntries.filterNot {
                it.relativePath.startsWith(".github/workflows/") &&
                    (it.relativePath.endsWith(".yml") || it.relativePath.endsWith(".yaml"))
            }
            val workflowRelPath = ".github/workflows/$workflowFileName"
            val workflowFile = File(stagingRoot, "__generated_workflow__/$workflowFileName").apply {
                parentFile?.mkdirs()
                writeText(workflowYaml, Charsets.UTF_8)
            }
            filtered + UploadSourceItem.DiskFile(
                relativePath = workflowRelPath,
                file = workflowFile,
                sizeBytes = workflowFile.length(),
                isExecutable = false
            )
        }

        val largeCount = finalEntries.count { it.sizeBytes >= GITHUB_BLOB_SAFE_LIMIT_BYTES }

        ZipProjectSummary(
            sourceFileName = fileName,
            sourceUriString = uri.toString(),
            totalSizeBytes = totalSize,
            detectedAppName = appName,
            detectedPackageName = packageName,
            detectedBuildType = buildType,
            generatedWorkflowFileName = workflowFileName,
            gradleVersion = gradleVersion,
            hasWrapperJar = hasWrapperJar,
            hasExistingWorkflow = hasExistingWorkflow,
            fileCount = finalEntries.size,
            largeFilesCount = largeCount,
            strippedRootFolder = strippedRoot,
            extractedIconBytes = iconBytes,
            stagingDirPath = stagingRoot.absolutePath,
            entries = finalEntries
        )
    }

    /**
     * Unpacks ANY ZIP file straight onto disk for Direct File Upload mode (NO workflow added, NO build filtering).
     * Streams every single entry with a constant 32 KB buffer.
     */
    suspend fun unpackZipForRawUpload(
        context: Context,
        uri: Uri,
        stagingRoot: File,
        onProgress: (extractedCount: Int, lastName: String) -> Unit = { _, _ -> }
    ): List<UploadSourceItem.DiskFile> = withContext(Dispatchers.IO) {
        val rawExtracted = mutableListOf<Pair<String, File>>()
        val buffer = ByteArray(32 * 1024)
        var count = 0

        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            ZipInputStream(inputStream.buffered(32 * 1024)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val rawPath = sanitizeEntryPath(entry.name)
                    if (!entry.isDirectory && rawPath.isNotBlank()) {
                        val fileOnly = rawPath.substringAfterLast('/')
                        val skipJunk = fileOnly == ".DS_Store" || fileOnly == "Thumbs.db" ||
                            rawPath.startsWith("__MACOSX/") || rawPath.startsWith(".git/")
                        if (!skipJunk) {
                            val destFile = resolveSafeChildFile(stagingRoot, rawPath)
                            if (destFile != null) {
                                destFile.parentFile?.mkdirs()
                                FileOutputStream(destFile).buffered(32 * 1024).use { fos ->
                                    var read = zis.read(buffer)
                                    while (read != -1) {
                                        fos.write(buffer, 0, read)
                                        read = zis.read(buffer)
                                    }
                                }
                                rawExtracted.add(rawPath to destFile)
                                count++
                                if (count == 1 || count % 25 == 0) {
                                    onProgress(count, rawPath)
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } ?: throw IllegalStateException("ZIP faylini ochib bo'lmadi.")

        if (rawExtracted.isEmpty()) {
            throw IllegalArgumentException("ZIP fayl ichida yuklash uchun fayllar topilmadi.")
        }

        // Strip single wrapping root folder if present so files land cleanly in repo root
        val firstSegments = rawExtracted.mapNotNull { (path, _) ->
            val idx = path.indexOf('/')
            if (idx > 0) path.substring(0, idx) else null
        }.distinct()
        val stripPrefix = if (rawExtracted.all { it.first.contains('/') } && firstSegments.size == 1) {
            "${firstSegments.first()}/"
        } else {
            null
        }

        rawExtracted.mapNotNull { (rawPath, file) ->
            val clean = if (stripPrefix != null) rawPath.removePrefix(stripPrefix) else rawPath
            if (clean.isBlank()) null
            else UploadSourceItem.DiskFile(
                relativePath = clean.trimStart('/'),
                file = file,
                sizeBytes = file.length(),
                isExecutable = clean.endsWith(".sh") || clean == "gradlew"
            )
        }
    }

    private fun sanitizeEntryPath(raw: String): String {
        val normalized = raw.replace('\\', '/').trimStart('/')
        if (normalized.isBlank()) return ""
        val parts = normalized.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        return parts.joinToString("/")
    }

    private fun resolveSafeChildFile(rootDir: File, relativePath: String): File? {
        val rootCanonical = rootDir.canonicalPath
        val candidate = File(rootDir, relativePath)
        val candidateCanonical = candidate.canonicalPath
        return if (candidateCanonical.startsWith(rootCanonical + File.separator)) {
            candidate
        } else {
            null
        }
    }

    private fun isConfigTextFile(path: String): Boolean {
        val lower = path.lowercase()
        return lower == "app/src/main/res/values/strings.xml" ||
            lower == "metadata.json" ||
            lower == "settings.gradle.kts" ||
            lower == "settings.gradle" ||
            lower == "build.gradle.kts" ||
            lower == "build.gradle" ||
            lower == "app/build.gradle.kts" ||
            lower == "app/build.gradle" ||
            lower == "gradle/wrapper/gradle-wrapper.properties" ||
            lower == "pubspec.yaml" ||
            lower == "package.json" ||
            lower == "cargo.toml" ||
            lower == "requirements.txt" ||
            lower == "pyproject.toml" ||
            lower.endsWith(".py")
    }

    private fun readFileUtf8Safe(file: File): String? {
        return runCatching {
            file.readText(Charsets.UTF_8)
        }.getOrNull()
    }

    internal fun detectProjectBuildType(
        metaEntries: List<ZipMetaEntry>,
        targetOverride: TargetOverride
    ): ProjectBuildType {
        val paths = metaEntries.map { it.relativePath }
        val hasPubspec = paths.any { it == "pubspec.yaml" }
        val hasAndroidGradle = paths.any {
            it == "app/build.gradle.kts" ||
                it == "app/build.gradle" ||
                it.endsWith("/AndroidManifest.xml") ||
                it == "AndroidManifest.xml"
        }
        val hasRootGradle = paths.any {
            it == "build.gradle.kts" || it == "build.gradle" ||
                it == "settings.gradle.kts" || it == "settings.gradle"
        }
        val hasWindowsFlutter = paths.any { it.startsWith("windows/") }
        val hasAndroidFlutter = paths.any { it.startsWith("android/") }
        val hasDotNet = paths.any { it.endsWith(".csproj", true) || it.endsWith(".sln", true) }
        val hasCargo = paths.any { it == "Cargo.toml" }
        val hasGo = paths.any { it == "go.mod" || it.endsWith(".go", true) }
        val packageJsonEntry = metaEntries.firstOrNull { it.relativePath == "package.json" }
        val packageJsonText = packageJsonEntry?.textSnippet.orEmpty().lowercase()
        val hasElectronOrNodeExe = packageJsonEntry != null && (
            packageJsonText.contains("electron") ||
                packageJsonText.contains("\"pkg\"") ||
                packageJsonText.contains("@yao-pkg/pkg") ||
                packageJsonText.contains("nexe")
            )
        val hasPython = paths.any {
            it == "requirements.txt" ||
                it == "pyproject.toml" ||
                it == "setup.py" ||
                it.endsWith(".spec", true) ||
                it.endsWith(".py", true)
        }
        val hasCpp = paths.any {
            it == "CMakeLists.txt" ||
                it.endsWith(".cpp", true) ||
                it.endsWith(".cc", true) ||
                it.endsWith(".c", true)
        }
        val hasPomXml = paths.any { it == "pom.xml" }
        val hasWeb = packageJsonEntry != null || paths.any { it == "index.html" }

        return when (targetOverride) {
            TargetOverride.ANDROID_APK -> {
                if (hasPubspec) ProjectBuildType.FLUTTER_APK else ProjectBuildType.ANDROID_APK
            }
            TargetOverride.WINDOWS_EXE -> {
                when {
                    hasPubspec -> ProjectBuildType.FLUTTER_WINDOWS
                    hasDotNet -> ProjectBuildType.DOTNET_WINDOWS
                    hasCargo -> ProjectBuildType.RUST_WINDOWS
                    hasGo -> ProjectBuildType.GO_WINDOWS
                    packageJsonEntry != null -> ProjectBuildType.ELECTRON_WINDOWS
                    hasCpp -> ProjectBuildType.CPP_WINDOWS
                    else -> ProjectBuildType.PYTHON_WINDOWS
                }
            }
            TargetOverride.AUTO -> {
                when {
                    hasPubspec && hasWindowsFlutter && !hasAndroidFlutter -> ProjectBuildType.FLUTTER_WINDOWS
                    hasPubspec -> ProjectBuildType.FLUTTER_APK
                    hasAndroidGradle -> ProjectBuildType.ANDROID_APK
                    hasRootGradle && metaEntries.any {
                        (it.relativePath == "build.gradle.kts" || it.relativePath == "build.gradle") &&
                            it.textSnippet.orEmpty().contains("com.android")
                    } -> ProjectBuildType.ANDROID_APK
                    hasDotNet -> ProjectBuildType.DOTNET_WINDOWS
                    hasElectronOrNodeExe -> ProjectBuildType.ELECTRON_WINDOWS
                    hasCargo -> ProjectBuildType.RUST_WINDOWS
                    hasGo -> ProjectBuildType.GO_WINDOWS
                    hasPython -> ProjectBuildType.PYTHON_WINDOWS
                    hasCpp -> ProjectBuildType.CPP_WINDOWS
                    hasPomXml || hasRootGradle -> ProjectBuildType.JAVA_JAR
                    hasWeb -> ProjectBuildType.WEB_BUILD
                    else -> ProjectBuildType.GENERIC_ARCHIVE
                }
            }
        }
    }

    private fun detectGradleVersion(entries: List<ZipMetaEntry>): String? {
        val text = entries.firstOrNull {
            it.relativePath == "gradle/wrapper/gradle-wrapper.properties"
        }?.textSnippet ?: return null
        val regex = Regex("""gradle-([0-9]+\.[0-9]+(?:\.[0-9]+)?)-(?:bin|all)\.zip""")
        return regex.find(text)?.groupValues?.getOrNull(1)
    }

    private fun detectAppName(entries: List<ZipMetaEntry>, fallback: String): String {
        entries.firstOrNull { it.relativePath == "app/src/main/res/values/strings.xml" }
            ?.textSnippet?.let { text ->
                val match = Regex("""<string\s+name="app_name"\s*>([^<]+)</string>""").find(text)
                val candidate = match?.groupValues?.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank() && candidate != "My Application") return candidate
            }

        entries.firstOrNull { it.relativePath == "pubspec.yaml" }
            ?.textSnippet?.let { text ->
                val candidate = Regex("""(?m)^name:\s*([A-Za-z0-9_-]+)""").find(text)?.groupValues?.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank()) return candidate
            }

        entries.firstOrNull { it.relativePath == "package.json" }
            ?.textSnippet?.let { text ->
                val candidate = Regex(""""name"\s*:\s*"([^"]+)"""").find(text)?.groupValues?.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank()) return candidate
            }

        entries.firstOrNull { it.relativePath == "Cargo.toml" }
            ?.textSnippet?.let { text ->
                val candidate = Regex("""(?m)^name\s*=\s*"([^"]+)"""").find(text)?.groupValues?.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank()) return candidate
            }

        entries.firstOrNull { it.relativePath == "metadata.json" }
            ?.textSnippet?.let { text ->
                val candidate = Regex(""""name"\s*:\s*"([^"]+)"""").find(text)?.groupValues?.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank()) return candidate
            }

        entries.firstOrNull { it.relativePath == "settings.gradle.kts" || it.relativePath == "settings.gradle" }
            ?.textSnippet?.let { text ->
                val candidate = Regex("""rootProject\.name\s*=\s*["']([^"']+)["']""").find(text)?.groupValues?.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank() && candidate != "My Application") return candidate
            }

        return fallback.ifBlank { "MyProject" }
    }

    private fun detectPackageName(entries: List<ZipMetaEntry>): String {
        val appGradleText = entries.firstOrNull {
            it.relativePath == "app/build.gradle.kts" || it.relativePath == "app/build.gradle"
        }?.textSnippet
        if (appGradleText != null) {
            Regex("""applicationId\s*=?\s*["']([^"']+)["']""").find(appGradleText)?.let { return it.groupValues[1] }
            Regex("""namespace\s*=?\s*["']([^"']+)["']""").find(appGradleText)?.let { return it.groupValues[1] }
        }
        entries.firstOrNull { it.relativePath == "pubspec.yaml" }?.let { return "flutter.app" }
        entries.firstOrNull { it.relativePath == "package.json" }?.let { return "node.electron.app" }
        entries.firstOrNull { it.relativePath.endsWith(".csproj", true) }?.let {
            return it.relativePath.substringAfterLast('/').removeSuffix(".csproj")
        }
        entries.firstOrNull { it.relativePath == "Cargo.toml" }?.let { return "rust.binary" }
        entries.firstOrNull { it.relativePath == "go.mod" }?.let { return "go.binary" }
        entries.firstOrNull { it.relativePath.endsWith(".py", true) }?.let { return "python.desktop" }
        entries.firstOrNull { it.relativePath == "CMakeLists.txt" || it.relativePath.endsWith(".cpp", true) }?.let {
            return "cpp.desktop"
        }
        return "com.forge.build"
    }

    private fun extractProjectIconBytes(entries: List<UploadSourceItem.DiskFile>): ByteArray? {
        val preferredOrder = listOf(
            "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png",
            "app/src/main/res/mipmap-xxhdpi/ic_launcher.png",
            "app/src/main/res/mipmap-xhdpi/ic_launcher.png",
            "app/src/main/res/mipmap-xxxhdpi/ic_launcher.webp",
            "app/src/main/res/mipmap-xxhdpi/ic_launcher.webp",
            "app/src/main/res/mipmap-hdpi/ic_launcher.png",
            "assets/icon.png",
            "icon.png",
            "logo.png",
            "build/icon.png"
        )
        for (path in preferredOrder) {
            val found = entries.firstOrNull {
                it.relativePath.equals(path, ignoreCase = true) && it.sizeBytes in 1L..(2L * 1024L * 1024L)
            }
            if (found != null) {
                return runCatching { found.file.readBytes() }.getOrNull()
            }
        }
        val fallback = entries.firstOrNull { entry ->
            entry.sizeBytes in 1L..(2L * 1024L * 1024L) &&
                (entry.relativePath.endsWith(".png", true) ||
                    entry.relativePath.endsWith(".jpg", true) ||
                    entry.relativePath.endsWith(".webp", true)) &&
                (entry.relativePath.contains("ic_launcher", true) ||
                    entry.relativePath.contains("logo", true) ||
                    entry.relativePath.contains("icon", true))
        }
        return fallback?.let { runCatching { it.file.readBytes() }.getOrNull() }
    }

    internal fun generateWorkflowYaml(
        buildType: ProjectBuildType,
        metaEntries: List<ZipMetaEntry>,
        appName: String,
        gradleVersion: String,
        preferWrapper: Boolean
    ): String {
        val safeExeName = appName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
            .ifBlank { "App" }

        return when (buildType) {
            ProjectBuildType.ANDROID_APK -> buildAndroidApkWorkflow(gradleVersion, preferWrapper)
            ProjectBuildType.FLUTTER_APK -> buildFlutterApkWorkflow()
            ProjectBuildType.FLUTTER_WINDOWS -> buildFlutterWindowsWorkflow()
            ProjectBuildType.PYTHON_WINDOWS -> buildPythonWindowsWorkflow(metaEntries, safeExeName)
            ProjectBuildType.DOTNET_WINDOWS -> buildDotNetWindowsWorkflow()
            ProjectBuildType.ELECTRON_WINDOWS -> buildElectronWindowsWorkflow(metaEntries, safeExeName)
            ProjectBuildType.RUST_WINDOWS -> buildRustWindowsWorkflow()
            ProjectBuildType.GO_WINDOWS -> buildGoWindowsWorkflow(safeExeName)
            ProjectBuildType.CPP_WINDOWS -> buildCppWindowsWorkflow(metaEntries, safeExeName)
            ProjectBuildType.JAVA_JAR -> buildJavaJarWorkflow(metaEntries, gradleVersion, preferWrapper)
            ProjectBuildType.WEB_BUILD -> buildWebWorkflow(metaEntries)
            ProjectBuildType.CUSTOM_WORKFLOW,
            ProjectBuildType.GENERIC_ARCHIVE -> buildGenericArchiveWorkflow(safeExeName)
        }
    }

    fun defaultAndroidWorkflowYaml(): String = buildAndroidApkWorkflow(
        gradleVersion = "8.11.1",
        preferWrapper = true
    )

    private fun buildAndroidApkWorkflow(gradleVersion: String, preferWrapper: Boolean): String {
        val gradleSetupBlock = if (preferWrapper) {
            """
            - name: Setup Gradle
              uses: gradle/actions/setup-gradle@v4
            """.trimIndent()
        } else {
            """
            - name: Setup Gradle
              uses: gradle/actions/setup-gradle@v4
              with:
                gradle-version: '$gradleVersion'
            """.trimIndent()
        }

        return """
name: Build Android APK

on:
  push:
  workflow_dispatch:

permissions:
  contents: read

jobs:
  build-apk:
    runs-on: ubuntu-latest
    env:
      JAVA_TOOL_OPTIONS: "-Djava.awt.headless=true"
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up JDK 21
        uses: actions/setup-java@v4
        with:
          distribution: 'temurin'
          java-version: '21'

      ${gradleSetupBlock.replace("\n", "\n      ")}

      - name: Ensure debug keystore
        run: |
          if [ ! -s "debug.keystore" ] && [ -s "debug.keystore.base64" ]; then
            echo "Decoding debug.keystore from debug.keystore.base64..."
            tr -d '\r\n ' < debug.keystore.base64 | base64 -d > debug.keystore || rm -f debug.keystore
            if [ -s "debug.keystore" ]; then
              keytool -list -keystore debug.keystore -storepass android >/dev/null 2>&1 || rm -f debug.keystore
            fi
          fi
          if [ ! -s "debug.keystore" ]; then
            echo "Generating fallback debug.keystore with keytool..."
            keytool -genkeypair -noprompt -keystore debug.keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
          fi

      - name: Build Debug APK
        run: |
          if [ -f "./gradlew" ] && [ -f "./gradle/wrapper/gradle-wrapper.jar" ]; then
            sed -i 's/\r$//' ./gradlew
            chmod +x ./gradlew
            ./gradlew assembleDebug --no-daemon --stacktrace
          else
            gradle assembleDebug --no-daemon --stacktrace
          fi

      - name: Collect APK outputs
        run: |
          mkdir -p apk_output
          find . -type f -name "*.apk" -path "*/build/outputs/apk/*" -exec cp {} apk_output/ \;
          ls -lh apk_output/

      - name: Upload APK Artifact
        uses: actions/upload-artifact@v4
        with:
          name: app-debug-apk
          path: apk_output/*.apk
          if-no-files-found: error
""".trimIndent() + "\n"
    }

    private fun buildFlutterApkWorkflow(): String = """
name: Build Flutter APK

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-flutter-apk:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: 'temurin'
          java-version: '17'

      - name: Set up Flutter
        uses: subosito/flutter-action@v2
        with:
          channel: 'stable'

      - name: Install dependencies
        run: flutter pub get

      - name: Build Flutter APK
        run: flutter build apk --debug

      - name: Upload APK Artifact
        uses: actions/upload-artifact@v4
        with:
          name: flutter-debug-apk
          path: build/app/outputs/flutter-apk/*.apk
          if-no-files-found: error
""".trimIndent() + "\n"

    private fun buildFlutterWindowsWorkflow(): String = """
name: Build Flutter Windows EXE

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-flutter-windows:
    runs-on: windows-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up Flutter
        uses: subosito/flutter-action@v2
        with:
          channel: 'stable'

      - name: Enable Windows Desktop
        run: flutter config --enable-windows-desktop

      - name: Install dependencies
        run: flutter pub get

      - name: Build Windows Release
        run: flutter build windows --release

      - name: Upload Windows Build Artifact
        uses: actions/upload-artifact@v4
        with:
          name: flutter-windows-exe
          path: build/windows/**/runner/Release/**
          if-no-files-found: error
""".trimIndent() + "\n"

    private fun buildPythonWindowsWorkflow(
        entries: List<ZipMetaEntry>,
        safeExeName: String
    ): String {
        val specFile = entries.firstOrNull { it.relativePath.endsWith(".spec", true) }?.relativePath
        val entryPy = listOf("main.py", "app.py", "run.py", "gui.py", "start.py", "index.py")
            .firstOrNull { candidate -> entries.any { it.relativePath.equals(candidate, true) } }
            ?: entries.firstOrNull { it.relativePath.endsWith(".py", true) && !it.relativePath.contains('/') }?.relativePath
            ?: entries.firstOrNull { it.relativePath.endsWith(".py", true) }?.relativePath
            ?: "main.py"

        val allPythonCode = entries.filter { it.relativePath.endsWith(".py", true) }
            .joinToString("\n") { it.textSnippet.orEmpty() }
        val isGuiApp = listOf("tkinter", "customtkinter", "PyQt", "PySide", "pygame", "kivy", "flet", "wx")
            .any { allPythonCode.contains(it, ignoreCase = true) }
        val icoFile = entries.firstOrNull { it.relativePath.endsWith(".ico", true) }?.relativePath
        val hasRequirements = entries.any { it.relativePath == "requirements.txt" }

        val buildCommand = if (specFile != null) {
            "pyinstaller --clean \"$specFile\""
        } else {
            val windowedFlag = if (isGuiApp) " --windowed" else ""
            val iconFlag = if (icoFile != null) " --icon=\"$icoFile\"" else ""
            "pyinstaller --onefile --clean$windowedFlag$iconFlag --name \"$safeExeName\" \"$entryPy\""
        }

        val reqStep = if (hasRequirements) {
            """
            - name: Install requirements
              run: pip install -r requirements.txt
            """.trimIndent()
        } else {
            """
            - name: Check pyproject dependencies
              shell: powershell
              run: |
                if (Test-Path "pyproject.toml") { pip install . }
            """.trimIndent()
        }

        return """
name: Build Windows Python EXE

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-exe:
    runs-on: windows-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up Python 3.11
        uses: actions/setup-python@v5
        with:
          python-version: '3.11'

      - name: Install PyInstaller
        run: |
          python -m pip install --upgrade pip
          pip install pyinstaller

      ${reqStep.replace("\n", "\n      ")}

      - name: Build Windows EXE
        run: $buildCommand

      - name: Upload EXE Artifact
        uses: actions/upload-artifact@v4
        with:
          name: windows-exe-output
          path: dist/*.exe
          if-no-files-found: error
""".trimIndent() + "\n"
    }

    private fun buildDotNetWindowsWorkflow(): String = """
name: Build Windows .NET EXE

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-dotnet-exe:
    runs-on: windows-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Setup .NET 8
        uses: actions/setup-dotnet@v4
        with:
          dotnet-version: '8.0.x'

      - name: Restore & Publish Single-File EXE
        run: |
          dotnet restore
          dotnet publish -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:EnableCompressionInSingleFile=true -o exe_output

      - name: Upload EXE Artifact
        uses: actions/upload-artifact@v4
        with:
          name: windows-dotnet-exe
          path: exe_output/*.exe
          if-no-files-found: error
""".trimIndent() + "\n"

    private fun buildElectronWindowsWorkflow(
        entries: List<ZipMetaEntry>,
        safeExeName: String
    ): String {
        val pkgJson = entries.firstOrNull { it.relativePath == "package.json" }?.textSnippet.orEmpty()
        val hasElectron = pkgJson.contains("electron", ignoreCase = true)

        val buildBlock = if (hasElectron) {
            """
            - name: Build Electron Windows EXE
              shell: powershell
              run: |
                if ((Get-Content package.json -Raw) -match '"dist"') {
                  npm run dist
                } elseif ((Get-Content package.json -Raw) -match '"build"') {
                  npm run build
                } else {
                  npx --yes electron-builder --win portable --x64 --publish never
                }
                New-Item -ItemType Directory -Force -Path exe_output | Out-Null
                Get-ChildItem -Recurse -Include *.exe -Path dist,out,build -ErrorAction SilentlyContinue | Where-Object { ${'$'}_.Name -notmatch 'unins|elevate' } | Copy-Item -Destination exe_output -Force
            """.trimIndent()
        } else {
            """
            - name: Package Node.js Windows EXE
              shell: powershell
              run: |
                New-Item -ItemType Directory -Force -Path exe_output | Out-Null
                npx --yes @yao-pkg/pkg . --targets node18-win-x64 --output "exe_output/$safeExeName.exe"
            """.trimIndent()
        }

        return """
name: Build Windows Node/Electron EXE

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-windows-exe:
    runs-on: windows-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up Node.js 20
        uses: actions/setup-node@v4
        with:
          node-version: '20'

      - name: Install dependencies
        run: npm install

      ${buildBlock.replace("\n", "\n      ")}

      - name: Upload EXE Artifact
        uses: actions/upload-artifact@v4
        with:
          name: windows-exe-output
          path: exe_output/*.exe
          if-no-files-found: error
""".trimIndent() + "\n"
    }

    private fun buildRustWindowsWorkflow(): String = """
name: Build Windows Rust EXE

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-rust-exe:
    runs-on: windows-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Setup Rust
        uses: dtolnay/rust-toolchain@stable

      - name: Build Release EXE
        run: cargo build --release

      - name: Collect EXE
        shell: powershell
        run: |
          New-Item -ItemType Directory -Force -Path exe_output | Out-Null
          Copy-Item target/release/*.exe exe_output/

      - name: Upload EXE Artifact
        uses: actions/upload-artifact@v4
        with:
          name: windows-rust-exe
          path: exe_output/*.exe
          if-no-files-found: error
""".trimIndent() + "\n"

    private fun buildGoWindowsWorkflow(safeExeName: String): String = """
name: Build Windows Go EXE

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-go-exe:
    runs-on: windows-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Setup Go
        uses: actions/setup-go@v5
        with:
          go-version: '1.22'

      - name: Build Windows EXE
        shell: powershell
        run: |
          New-Item -ItemType Directory -Force -Path exe_output | Out-Null
          ${'$'}env:GOOS = "windows"
          ${'$'}env:GOARCH = "amd64"
          go build -o "exe_output/$safeExeName.exe" .

      - name: Upload EXE Artifact
        uses: actions/upload-artifact@v4
        with:
          name: windows-go-exe
          path: exe_output/*.exe
          if-no-files-found: error
""".trimIndent() + "\n"

    private fun buildCppWindowsWorkflow(
        entries: List<ZipMetaEntry>,
        safeExeName: String
    ): String {
        val hasCMake = entries.any { it.relativePath == "CMakeLists.txt" }
        val buildStep = if (hasCMake) {
            """
            - name: Configure and Build CMake
              shell: powershell
              run: |
                cmake -B build -DCMAKE_BUILD_TYPE=Release
                cmake --build build --config Release
                New-Item -ItemType Directory -Force -Path exe_output | Out-Null
                Get-ChildItem -Path build -Recurse -Filter *.exe | Copy-Item -Destination exe_output -Force
            """.trimIndent()
        } else {
            val hasCppFiles = entries.any {
                it.relativePath.endsWith(".cpp", true) || it.relativePath.endsWith(".cc", true)
            }
            val compiler = if (hasCppFiles) "g++" else "gcc"
            val extPattern = if (hasCppFiles) "*.cpp" else "*.c"
            """
            - name: Compile Static Windows EXE
              shell: pwsh
              run: |
                New-Item -ItemType Directory -Force -Path exe_output | Out-Null
                ${'$'}sources = Get-ChildItem -Recurse -Filter $extPattern | ForEach-Object { ${'$'}_.FullName }
                & $compiler -O2 -static @sources -o "exe_output/$safeExeName.exe"
            """.trimIndent()
        }

        return """
name: Build Windows C/C++ EXE

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-cpp-exe:
    runs-on: windows-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      ${buildStep.replace("\n", "\n      ")}

      - name: Upload EXE Artifact
        uses: actions/upload-artifact@v4
        with:
          name: windows-cpp-exe
          path: exe_output/*.exe
          if-no-files-found: error
""".trimIndent() + "\n"
    }

    private fun buildJavaJarWorkflow(
        entries: List<ZipMetaEntry>,
        gradleVersion: String,
        preferWrapper: Boolean
    ): String {
        val isMaven = entries.any { it.relativePath == "pom.xml" }
        val buildSteps = if (isMaven) {
            """
            - name: Build with Maven
              run: mvn package -DskipTests
            - name: Collect JAR
              run: |
                mkdir -p jar_output
                find target -maxdepth 2 -name "*.jar" ! -name "*original*" -exec cp {} jar_output/ \;
            """.trimIndent()
        } else {
            val setupGradle = if (preferWrapper) {
                "- name: Setup Gradle\n  uses: gradle/actions/setup-gradle@v4"
            } else {
                "- name: Setup Gradle\n  uses: gradle/actions/setup-gradle@v4\n  with:\n    gradle-version: '$gradleVersion'"
            }
            """
            $setupGradle
            - name: Build JAR
              run: |
                if [ -f "./gradlew" ] && [ -f "./gradle/wrapper/gradle-wrapper.jar" ]; then
                  chmod +x ./gradlew
                  ./gradlew build -x test --no-daemon
                else
                  gradle build -x test --no-daemon
                fi
                mkdir -p jar_output
                find . -type f -name "*.jar" -path "*/build/libs/*" -exec cp {} jar_output/ \;
            """.trimIndent()
        }

        return """
name: Build Java JAR

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-jar:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up JDK 21
        uses: actions/setup-java@v4
        with:
          distribution: 'temurin'
          java-version: '21'

      ${buildSteps.replace("\n", "\n      ")}

      - name: Upload JAR Artifact
        uses: actions/upload-artifact@v4
        with:
          name: java-jar-output
          path: jar_output/*.jar
          if-no-files-found: error
""".trimIndent() + "\n"
    }

    private fun buildWebWorkflow(entries: List<ZipMetaEntry>): String {
        val hasPackageJson = entries.any { it.relativePath == "package.json" }
        val buildSteps = if (hasPackageJson) {
            """
            - name: Setup Node.js
              uses: actions/setup-node@v4
              with:
                node-version: '20'
            - name: Install & Build
              run: |
                npm install
                npm run build || true
                mkdir -p web_output
                if [ -d "dist" ]; then cp -r dist/* web_output/; elif [ -d "build" ]; then cp -r build/* web_output/; else cp -r . web_output/; fi
            """.trimIndent()
        } else {
            """
            - name: Package Web Files
              run: |
                mkdir -p web_output
                cp -r * web_output/ || true
            """.trimIndent()
        }

        return """
name: Build Web Bundle

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build-web:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      ${buildSteps.replace("\n", "\n      ")}

      - name: Upload Web Artifact
        uses: actions/upload-artifact@v4
        with:
          name: web-build-output
          path: web_output/**
          if-no-files-found: error
""".trimIndent() + "\n"
    }

    private fun buildGenericArchiveWorkflow(safeExeName: String): String = """
name: Build Project Artifact

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  package-artifact:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Package Build Output
        run: |
          mkdir -p build_output
          zip -r "build_output/${safeExeName}-build.zip" . -x ".git/*" ".github/*"

      - name: Upload Build Artifact
        uses: actions/upload-artifact@v4
        with:
          name: project-build-output
          path: build_output/*
          if-no-files-found: error
""".trimIndent() + "\n"
}
