package com.example.data.model

import android.net.Uri
import java.io.File

enum class WorkMode(val label: String) {
    MOBILE_APP("Mobil ilova"),
    FILE_UPLOAD("Fayl yuklash")
}

enum class BuildPhase(val stepIndex: Int, val totalSteps: Int) {
    IDLE(0, 7),
    INSPECTING_ZIP(1, 7),
    CONNECTING_GITHUB(2, 7),
    CREATING_REPO(3, 7),
    UPLOADING_FILES(4, 7),
    TRIGGERING_BUILD(5, 7),
    BUILDING_ON_GITHUB(6, 7),
    DOWNLOADING_ARTIFACT(7, 7),
    EXTRACTING_ARTIFACT(7, 7),
    READY(7, 7),
    FAILED(0, 7);

    val isRunning: Boolean
        get() = this != IDLE && this != READY && this != FAILED
}

enum class TargetOverride(val label: String) {
    AUTO("Avtomatik"),
    ANDROID_APK("Android (.apk)"),
    WINDOWS_EXE("Windows (.exe)")
}

enum class ProjectBuildType(
    val id: String,
    val displayLabel: String,
    val outputBadge: String,
    val workflowFileName: String
) {
    ANDROID_APK("ANDROID_APK", "Android Gradle -> APK", "APK", "android-apk.yml"),
    FLUTTER_APK("FLUTTER_APK", "Flutter -> Android APK", "APK", "flutter-apk.yml"),
    FLUTTER_WINDOWS("FLUTTER_WINDOWS", "Flutter -> Windows EXE", "EXE", "flutter-windows.yml"),
    PYTHON_WINDOWS("PYTHON_WINDOWS", "Python -> Windows EXE", "EXE", "windows-python-exe.yml"),
    DOTNET_WINDOWS("DOTNET_WINDOWS", ".NET / C# -> Windows EXE", "EXE", "windows-dotnet-exe.yml"),
    ELECTRON_WINDOWS("ELECTRON_WINDOWS", "Electron / Node -> Windows EXE", "EXE", "windows-node-exe.yml"),
    RUST_WINDOWS("RUST_WINDOWS", "Rust -> Windows EXE", "EXE", "windows-rust-exe.yml"),
    GO_WINDOWS("GO_WINDOWS", "Go -> Windows EXE", "EXE", "windows-go-exe.yml"),
    CPP_WINDOWS("CPP_WINDOWS", "C / C++ -> Windows EXE", "EXE", "windows-cpp-exe.yml"),
    JAVA_JAR("JAVA_JAR", "Java / Kotlin -> JAR", "JAR", "java-jar.yml"),
    WEB_BUILD("WEB_BUILD", "Web Loyiha -> ZIP", "ZIP", "web-build.yml"),
    CUSTOM_WORKFLOW("CUSTOM_WORKFLOW", "Mavjud GitHub Workflow", "BUILD", "custom.yml"),
    GENERIC_ARCHIVE("GENERIC_ARCHIVE", "Umumiy Loyiha -> Artifact", "BUILD", "generic-build.yml")
}

enum class LogLevel(val tag: String) {
    INFO("INFO"),
    GIT("GIT"),
    BUILD("BUILD"),
    SUCCESS("OK"),
    WARN("WARN"),
    ERROR("ERR")
}

data class TerminalLogLine(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val message: String
)

/**
 * Memory-safe upload item backed by either a staged disk File OR a direct SAF content Uri.
 * Neither holds file contents in RAM, allowing unlimited MB/GB uploads without OutOfMemoryError.
 */
sealed class UploadSourceItem {
    abstract val relativePath: String
    abstract val sizeBytes: Long
    abstract val isExecutable: Boolean

    data class DiskFile(
        override val relativePath: String,
        val file: File,
        override val sizeBytes: Long,
        override val isExecutable: Boolean = false
    ) : UploadSourceItem()

    data class ContentUri(
        override val relativePath: String,
        val uri: Uri,
        override val sizeBytes: Long,
        override val isExecutable: Boolean = false
    ) : UploadSourceItem()
}

data class SelectedUploadItemInfo(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val isZip: Boolean
)

data class ZipProjectSummary(
    val sourceFileName: String,
    val sourceUriString: String,
    val totalSizeBytes: Long,
    val detectedAppName: String,
    val detectedPackageName: String,
    val detectedBuildType: ProjectBuildType,
    val generatedWorkflowFileName: String,
    val gradleVersion: String?,
    val hasWrapperJar: Boolean,
    val hasExistingWorkflow: Boolean,
    val fileCount: Int,
    val largeFilesCount: Int,
    val strippedRootFolder: String?,
    val extractedIconBytes: ByteArray?,
    val stagingDirPath: String,
    val entries: List<UploadSourceItem.DiskFile>
)

data class BuildSessionState(
    val phase: BuildPhase = BuildPhase.IDLE,
    val workMode: WorkMode = WorkMode.MOBILE_APP,
    val animatedStatusTitle: String = "Tayyor — ZIP fayl tanlang",
    val animatedStatusDetail: String = "GitHub ma'lumotlaringizni kiriting va loyiha ZIP faylini yuklang.",
    val progress: Float = 0f,
    val uploadDone: Int = 0,
    val uploadTotal: Int = 0,
    val uploadedBytes: Long = 0L,
    val totalUploadBytes: Long = 0L,
    val activeWorkflowUrl: String? = null,
    val activeRepoUrl: String? = null,
    val activeReleaseUrl: String? = null,
    val activeRunId: Long? = null,
    val latestReadyApkId: Long? = null,
    val latestReadyApkName: String? = null,
    val latestReadyApkPath: String? = null,
    val latestReadyDownloadsUri: String? = null,
    val latestReadySizeBytes: Long = 0L,
    val latestReadyArtifactType: String = "APK",
    val uploadRepoFilesCount: Int = 0,
    val uploadReleaseFilesCount: Int = 0,
    val errorMessage: String? = null
)
