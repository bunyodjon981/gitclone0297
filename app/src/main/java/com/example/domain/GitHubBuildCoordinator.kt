package com.example.domain

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.example.data.local.BuiltApkEntity
import com.example.data.local.BuiltApkRepository
import com.example.data.model.BuildPhase
import com.example.data.model.BuildSessionState
import com.example.data.model.LogLevel
import com.example.data.model.SelectedUploadItemInfo
import com.example.data.model.TargetOverride
import com.example.data.model.TerminalLogLine
import com.example.data.model.UploadSourceItem
import com.example.data.model.WorkMode
import com.example.data.model.ZipProjectSummary
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.remote.CreateCommitRequest
import com.example.data.remote.CreateReleaseRequest
import com.example.data.remote.CreateRepoRequest
import com.example.data.remote.CreateTreeRequest
import com.example.data.remote.GitHubApiService
import com.example.data.remote.GitHubClientFactory
import com.example.data.remote.GitHubReleaseItem
import com.example.data.remote.GitHubRepoResponse
import com.example.data.remote.GitTreeEntryInput
import com.example.data.remote.PutFileContentRequest
import com.example.data.remote.StreamingBinarySliceRequestBody
import com.example.data.remote.StreamingGitBlobRequestBody
import com.example.data.remote.UpdateRefRequest
import com.example.data.remote.WorkflowDispatchRequest
import com.example.data.remote.WorkflowRunItem
import com.example.service.ApkBuildForegroundService
import com.example.service.BuildNotificationHelper
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class GitHubBuildCoordinator(
    private val appContext: Context,
    private val apkRepository: BuiltApkRepository,
    private val preferencesRepository: UserPreferencesRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeBuildJob: Job? = null
    private val logIdCounter = AtomicLong(1L)
    private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _sessionState = MutableStateFlow(BuildSessionState())
    val sessionState: StateFlow<BuildSessionState> = _sessionState.asStateFlow()

    private val _logs = MutableStateFlow<List<TerminalLogLine>>(
        listOf(
            TerminalLogLine(
                id = 0L,
                timestamp = timeFormatter.format(Date()),
                level = LogLevel.INFO,
                message = "APK Forge tayyor. 'Mobil ilova' (APK/EXE build) yoki 'Fayl yuklash' (cheksiz hajmli yuklash) usulini tanlang."
            )
        )
    )
    val logs: StateFlow<List<TerminalLogLine>> = _logs.asStateFlow()

    private var notificationsEnabledCache: Boolean = true

    init {
        scope.launch {
            preferencesRepository.settingsFlow.collect { settings ->
                notificationsEnabledCache = settings.notificationsEnabled
                if (!settings.notificationsEnabled) {
                    ApkBuildForegroundService.stop(appContext)
                    BuildNotificationHelper.cancelAll(appContext)
                } else if (_sessionState.value.phase.isRunning) {
                    val state = _sessionState.value
                    ApkBuildForegroundService.startOrUpdate(
                        context = appContext,
                        statusText = state.animatedStatusTitle,
                        progressPercent = (state.progress * 100).toInt(),
                        indeterminate = state.progress <= 0.02f
                    )
                }
            }
        }
    }

    fun clearLogs() {
        _logs.value = listOf(
            TerminalLogLine(
                id = logIdCounter.getAndIncrement(),
                timestamp = timeFormatter.format(Date()),
                level = LogLevel.INFO,
                message = "Terminal tozalandi."
            )
        )
    }

    fun cancelBuild() {
        activeBuildJob?.cancel()
        activeBuildJob = null
        ApkBuildForegroundService.stop(appContext)
        BuildNotificationHelper.cancelAll(appContext)
        appendLog(LogLevel.WARN, "Jarayon foydalanuvchi tomonidan to'xtatildi.")
        _sessionState.update {
            it.copy(
                phase = BuildPhase.IDLE,
                animatedStatusTitle = "Jarayon bekor qilindi",
                animatedStatusDetail = "Qaytadan boshlash uchun tugmani bosing.",
                progress = 0f
            )
        }
    }

    // -------------------------------------------------------------------------
    // MODE 1: MOBIL ILOVA (Repo -> Extract ZIP to disk -> Upload -> Build -> Download APK/EXE)
    // -------------------------------------------------------------------------
    fun startBuildPipeline(
        usernameInput: String,
        tokenInput: String,
        repoNameInput: String,
        isPrivateRepo: Boolean,
        zipUri: Uri,
        cachedSummary: ZipProjectSummary?,
        targetOverride: TargetOverride = TargetOverride.AUTO
    ) {
        if (_sessionState.value.phase.isRunning) return

        val cleanUser = usernameInput.trim()
        val cleanToken = tokenInput.trim()
        val cleanRepo = sanitizeRepoName(repoNameInput.trim())

        if (!validateInputs(cleanUser, cleanToken, cleanRepo, WorkMode.MOBILE_APP)) return

        activeBuildJob = scope.launch {
            val startedAtMs = System.currentTimeMillis()
            val notificationsEnabled = preferencesRepository.settingsFlow.first().notificationsEnabled
            notificationsEnabledCache = notificationsEnabled

            if (notificationsEnabled) {
                ApkBuildForegroundService.startOrUpdate(
                    context = appContext,
                    statusText = "GitHub ulanish tayyorlanmoqda...",
                    progressPercent = 4,
                    indeterminate = true
                )
            }

            try {
                preferencesRepository.saveCredentials(cleanUser, cleanToken, cleanRepo, isPrivateRepo)

                // STEP 1: Connect to GitHub
                updatePhase(
                    phase = BuildPhase.CONNECTING_GITHUB,
                    workMode = WorkMode.MOBILE_APP,
                    title = "GitHub'ga ulanilmoqda...",
                    detail = "@$cleanUser hisobi va token tekshirilmoqda.",
                    progress = 0.06f
                )
                appendLog(LogLevel.GIT, "GitHub API bilan ulanish o'rnatilmoqda...")
                val api = GitHubClientFactory.createService(cleanToken)
                val streamingClient = GitHubClientFactory.createStreamingUploadClient(cleanToken)
                val owner = verifyGitHubUser(api, cleanUser)

                // STEP 2: Create repository FIRST with given name
                updatePhase(
                    phase = BuildPhase.CREATING_REPO,
                    workMode = WorkMode.MOBILE_APP,
                    title = "Repository yaratilmoqda...",
                    detail = "$owner/$cleanRepo avtomatik tayyorlanmoqda.",
                    progress = 0.12f
                )
                appendLog(LogLevel.GIT, "Repository tekshirilmoqda / yaratilmoqda: $owner/$cleanRepo")
                val repoInfo = ensureRepository(api, owner, cleanRepo, isPrivateRepo)
                val defaultBranch = repoInfo.defaultBranch.ifBlank { "main" }
                _sessionState.update { it.copy(activeRepoUrl = repoInfo.htmlUrl) }
                appendLog(LogLevel.SUCCESS, "Repository tayyor: ${repoInfo.htmlUrl} (branch: $defaultBranch)")

                val initialHeadSha = ensureInitialHeadCommit(api, owner, cleanRepo, defaultBranch)

                // STEP 3: Inspect & extract ZIP directly to disk (zero RAM blowup!)
                updatePhase(
                    phase = BuildPhase.INSPECTING_ZIP,
                    workMode = WorkMode.MOBILE_APP,
                    title = "ZIP fayl ochilmoqda...",
                    detail = "Fayllar xotirani to'ldirmasdan diskka chiqarilmoqda...",
                    progress = 0.18f
                )
                appendLog(LogLevel.INFO, "ZIP arxivi diskka ochilmoqda va tahlil qilinmoqda...")

                val summary = cachedSummary?.takeIf { File(it.stagingDirPath).exists() }
                    ?: ZipProjectInspector.inspectZipToDisk(
                        context = appContext,
                        uri = zipUri,
                        fallbackRepoName = cleanRepo,
                        targetOverride = targetOverride
                    )

                val targetBadge = summary.detectedBuildType.outputBadge
                appendLog(
                    LogLevel.SUCCESS,
                    "ZIP ochildi: ${summary.fileCount} ta fayl (${formatBytes(summary.totalSizeBytes)}) | Loyiha: '${summary.detectedAppName}' | Turi: ${summary.detectedBuildType.displayLabel}"
                )
                if (summary.largeFilesCount > 0) {
                    appendLog(
                        LogLevel.WARN,
                        "${summary.largeFilesCount} ta katta fayl (>=95 MB) aniqlandi — ular avtomatik GitHub Releases ga yuklanadi."
                    )
                }
                if (!summary.hasExistingWorkflow) {
                    appendLog(
                        LogLevel.BUILD,
                        "Avtomatik workflow tayyorlandi: .github/workflows/${summary.generatedWorkflowFileName}"
                    )
                }

                // Order workflow files LAST so GitHub Actions starts only after all project files exist
                val workflowItems = summary.entries.filter { it.relativePath.startsWith(".github/workflows/") }
                val projectItems = summary.entries.filterNot { it.relativePath.startsWith(".github/workflows/") }
                val orderedItems = projectItems + workflowItems

                // STEP 4: Stream upload ALL files in batched commits (zero OOM, auto retry, rate-limit safe)
                val uploadStats = uploadItemsUnlimited(
                    api = api,
                    streamingClient = streamingClient,
                    owner = owner,
                    repo = cleanRepo,
                    branch = defaultBranch,
                    initialHeadSha = initialHeadSha,
                    items = orderedItems,
                    workMode = WorkMode.MOBILE_APP,
                    progressStart = 0.22f,
                    progressEnd = 0.54f,
                    commitMessagePrefix = "Upload project via APK Forge"
                )
                val finalCommitSha = uploadStats.lastCommitSha ?: initialHeadSha
                appendLog(
                    LogLevel.SUCCESS,
                    "Barcha fayllar yuklandi! Repo: ${uploadStats.repoFilesUploaded} ta | Release: ${uploadStats.releaseFilesUploaded} ta"
                )

                // STEP 5: Wait for GitHub Actions workflow run
                updatePhase(
                    phase = BuildPhase.TRIGGERING_BUILD,
                    workMode = WorkMode.MOBILE_APP,
                    title = "GitHub Actions ishga tushmoqda...",
                    detail = "$targetBadge yig'ish navbati kutilmoqda.",
                    progress = 0.57f
                )
                appendLog(LogLevel.BUILD, "GitHub Actions workflow ishga tushishi kutilmoqda...")

                val runItem = waitForWorkflowRun(
                    api = api,
                    owner = owner,
                    repo = cleanRepo,
                    commitSha = finalCommitSha,
                    branch = defaultBranch,
                    workflowFileName = summary.generatedWorkflowFileName
                )
                appendLog(LogLevel.BUILD, "Build boshlandi (Run #${runItem.id}): ${runItem.htmlUrl.orEmpty()}")
                _sessionState.update {
                    it.copy(activeRunId = runItem.id, activeWorkflowUrl = runItem.htmlUrl)
                }

                // STEP 6: Monitor live build steps
                updatePhase(
                    phase = BuildPhase.BUILDING_ON_GITHUB,
                    workMode = WorkMode.MOBILE_APP,
                    title = "GitHub $targetBadge yigʻmoqda...",
                    detail = "${summary.detectedBuildType.displayLabel} bajarilmoqda.",
                    progress = 0.62f
                )

                val completedRun = monitorWorkflowRunUntilDone(
                    api = api,
                    owner = owner,
                    repo = cleanRepo,
                    runId = runItem.id,
                    targetBadge = targetBadge
                )
                if (completedRun.conclusion != "success") {
                    throw IllegalStateException(
                        "GitHub Actions build muvaffaqiyatsiz tugadi (natija: ${completedRun.conclusion ?: "unknown"}). Repo Actions bo'limidan batafsil logni ko'ring."
                    )
                }
                appendLog(LogLevel.SUCCESS, "GitHub Actions $targetBadge buildini muvaffaqiyatli tugatdi!")

                // STEP 7: Stream-download artifact directly to disk & auto-extract APK/EXE
                updatePhase(
                    phase = BuildPhase.DOWNLOADING_ARTIFACT,
                    workMode = WorkMode.MOBILE_APP,
                    title = "Tayyor $targetBadge yuklab olinmoqda...",
                    detail = "GitHub artifact fayli diskka oqimli yuklanmoqda...",
                    progress = 0.86f
                )

                val tempDownloadDir = File(appContext.cacheDir, "forge_downloads").apply {
                    if (exists()) deleteRecursively()
                    mkdirs()
                }
                val (directAssetName, downloadedFile) = downloadBuiltArtifactToFile(
                    api = api,
                    token = cleanToken,
                    owner = owner,
                    repo = cleanRepo,
                    runId = runItem.id,
                    targetDir = tempDownloadDir
                )
                appendLog(LogLevel.INFO, "Yuklab olindi: ${formatBytes(downloadedFile.length())}")

                updatePhase(
                    phase = BuildPhase.EXTRACTING_ARTIFACT,
                    workMode = WorkMode.MOBILE_APP,
                    title = "Tayyor fayl ajratilib saqlanmoqda...",
                    detail = "ZIP ichidan chiqarilib, Download/APKForge ga saqlanmoqda.",
                    progress = 0.94f
                )

                val extracted = ApkStorageHelper.processDownloadedFileAndSave(
                    context = appContext,
                    sourceFile = downloadedFile,
                    preferredBaseName = summary.detectedAppName,
                    directAssetName = directAssetName
                ) { msg ->
                    appendLog(LogLevel.INFO, msg)
                }
                runCatching { tempDownloadDir.deleteRecursively() }

                val savedIconPath = ApkStorageHelper.saveIconBytes(
                    context = appContext,
                    iconBytes = summary.extractedIconBytes,
                    prefix = cleanRepo
                )

                val durationSec = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt().coerceAtLeast(1)
                val insertedId = apkRepository.insert(
                    BuiltApkEntity(
                        appName = summary.detectedAppName,
                        repoName = cleanRepo,
                        ownerUsername = owner,
                        packageName = summary.detectedPackageName,
                        fileName = extracted.fileName,
                        localFilePath = extracted.localFile.absolutePath,
                        downloadsUri = extracted.downloadsUri,
                        iconPath = savedIconPath,
                        fileSizeBytes = extracted.sizeBytes,
                        runId = runItem.id,
                        repoHtmlUrl = repoInfo.htmlUrl,
                        buildDurationSec = durationSec,
                        artifactType = extracted.artifactType
                    )
                )

                val downloadNotice = if (extracted.downloadsUri != null) {
                    "Download/APKForge/${extracted.fileName}"
                } else {
                    "Ilova ichida saqlandi"
                }
                appendLog(
                    LogLevel.SUCCESS,
                    "${extracted.artifactType} tayyor! '${extracted.fileName}' (${formatBytes(extracted.sizeBytes)}) -> $downloadNotice"
                )

                ApkBuildForegroundService.stop(appContext)
                if (notificationsEnabledCache) {
                    BuildNotificationHelper.showResultNotification(
                        context = appContext,
                        isSuccess = true,
                        appName = summary.detectedAppName,
                        detailText = "${extracted.fileName} (${formatBytes(extracted.sizeBytes)}) yuklab olindi va tayyor!"
                    )
                }

                _sessionState.update {
                    it.copy(
                        phase = BuildPhase.READY,
                        workMode = WorkMode.MOBILE_APP,
                        animatedStatusTitle = "${extracted.artifactType} tayyor! Yuklab oling",
                        animatedStatusDetail = "${extracted.fileName} (${formatBytes(extracted.sizeBytes)}) • $downloadNotice",
                        progress = 1f,
                        latestReadyApkId = insertedId,
                        latestReadyApkName = extracted.fileName,
                        latestReadyApkPath = extracted.localFile.absolutePath,
                        latestReadyDownloadsUri = extracted.downloadsUri,
                        latestReadySizeBytes = extracted.sizeBytes,
                        latestReadyArtifactType = extracted.artifactType,
                        uploadRepoFilesCount = uploadStats.repoFilesUploaded,
                        uploadReleaseFilesCount = uploadStats.releaseFilesUploaded,
                        activeReleaseUrl = uploadStats.releaseHtmlUrl,
                        errorMessage = null
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                handleFailure(cleanRepo, WorkMode.MOBILE_APP, e)
            }
        }
    }

    // -------------------------------------------------------------------------
    // MODE 2: FAYL YUKLASH (Direct Unlimited Upload — NO Build, NO MB/GB limit)
    // -------------------------------------------------------------------------
    fun startDirectUploadPipeline(
        usernameInput: String,
        tokenInput: String,
        repoNameInput: String,
        isPrivateRepo: Boolean,
        selectedItems: List<SelectedUploadItemInfo>,
        unpackZipFiles: Boolean
    ) {
        if (_sessionState.value.phase.isRunning) return

        val cleanUser = usernameInput.trim()
        val cleanToken = tokenInput.trim()
        val cleanRepo = sanitizeRepoName(repoNameInput.trim())

        if (!validateInputs(cleanUser, cleanToken, cleanRepo, WorkMode.FILE_UPLOAD)) return
        if (selectedItems.isEmpty()) {
            appendLog(LogLevel.WARN, "Yuklash uchun kamida bitta fayl tanlang.")
            return
        }

        activeBuildJob = scope.launch {
            val startedAtMs = System.currentTimeMillis()
            val notificationsEnabled = preferencesRepository.settingsFlow.first().notificationsEnabled
            notificationsEnabledCache = notificationsEnabled

            if (notificationsEnabled) {
                ApkBuildForegroundService.startOrUpdate(
                    context = appContext,
                    statusText = "GitHub'ga fayllar yuklanmoqda...",
                    progressPercent = 4,
                    indeterminate = true
                )
            }

            val stagingRoot = File(appContext.cacheDir, "forge_staging/upload_${System.currentTimeMillis()}")
            var createdStaging = false

            try {
                preferencesRepository.saveCredentials(cleanUser, cleanToken, cleanRepo, isPrivateRepo)

                // STEP 1: Connect to GitHub
                updatePhase(
                    phase = BuildPhase.CONNECTING_GITHUB,
                    workMode = WorkMode.FILE_UPLOAD,
                    title = "GitHub'ga ulanilmoqda...",
                    detail = "@$cleanUser hisobi tekshirilmoqda.",
                    progress = 0.06f
                )
                val api = GitHubClientFactory.createService(cleanToken)
                val streamingClient = GitHubClientFactory.createStreamingUploadClient(cleanToken)
                val owner = verifyGitHubUser(api, cleanUser)

                // STEP 2: Create or open repository
                updatePhase(
                    phase = BuildPhase.CREATING_REPO,
                    workMode = WorkMode.FILE_UPLOAD,
                    title = "Repository tayyorlanmoqda...",
                    detail = "$owner/$cleanRepo tekshirilmoqda / yaratilmoqda.",
                    progress = 0.12f
                )
                val repoInfo = ensureRepository(api, owner, cleanRepo, isPrivateRepo)
                val defaultBranch = repoInfo.defaultBranch.ifBlank { "main" }
                _sessionState.update { it.copy(activeRepoUrl = repoInfo.htmlUrl) }
                appendLog(LogLevel.SUCCESS, "Repository tayyor: ${repoInfo.htmlUrl} (branch: $defaultBranch)")

                val initialHeadSha = ensureInitialHeadCommit(api, owner, cleanRepo, defaultBranch)

                // STEP 3: Prepare upload list (unpack ZIPs on disk if toggled ON, stream other URIs directly!)
                updatePhase(
                    phase = BuildPhase.INSPECTING_ZIP,
                    workMode = WorkMode.FILE_UPLOAD,
                    title = "Fayllar tayyorlanmoqda...",
                    detail = "Hech qanday MB cheklovisiz oqimli yuklashga tayyorlanmoqda.",
                    progress = 0.18f
                )
                val uploadItems = mutableListOf<UploadSourceItem>()

                for (item in selectedItems) {
                    if (unpackZipFiles && item.isZip) {
                        createdStaging = true
                        stagingRoot.mkdirs()
                        val subDir = File(stagingRoot, "zip_${uploadItems.size}_${System.currentTimeMillis()}").apply {
                            mkdirs()
                        }
                        appendLog(LogLevel.INFO, "ZIP ochilmoqda: ${item.displayName}...")
                        val unpacked = ZipProjectInspector.unpackZipForRawUpload(
                            context = appContext,
                            uri = item.uri,
                            stagingRoot = subDir
                        ) { count, last ->
                            appendLog(LogLevel.INFO, "ZIP ochilmoqda [$count fayl]: $last")
                        }
                        appendLog(LogLevel.SUCCESS, "'${item.displayName}' dan ${unpacked.size} ta fayl chiqarildi.")
                        uploadItems.addAll(unpacked)
                    } else {
                        val size = if (item.sizeBytes > 0L) item.sizeBytes else resolveUriSizeFallback(item.uri)
                        uploadItems.add(
                            UploadSourceItem.ContentUri(
                                relativePath = item.displayName.replace('\\', '/').trimStart('/'),
                                uri = item.uri,
                                sizeBytes = size,
                                isExecutable = item.displayName.endsWith(".sh")
                            )
                        )
                    }
                }

                if (uploadItems.isEmpty()) {
                    throw IllegalArgumentException("Yuklash uchun fayl topilmadi.")
                }

                val totalBytes = uploadItems.sumOf { it.sizeBytes.coerceAtLeast(0L) }
                appendLog(
                    LogLevel.INFO,
                    "Yuklash boshlandi: ${uploadItems.size} ta fayl | Jami hajm: ${formatBytes(totalBytes)}"
                )

                // STEP 4: Stream upload ALL files (unlimited size, auto Release & chunking >=95MB / >1.9GB)
                val stats = uploadItemsUnlimited(
                    api = api,
                    streamingClient = streamingClient,
                    owner = owner,
                    repo = cleanRepo,
                    branch = defaultBranch,
                    initialHeadSha = initialHeadSha,
                    items = uploadItems,
                    workMode = WorkMode.FILE_UPLOAD,
                    progressStart = 0.22f,
                    progressEnd = 0.96f,
                    commitMessagePrefix = "Upload files via APK Forge"
                )

                val durationSec = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt().coerceAtLeast(1)
                val summaryDetail = buildString {
                    append("${stats.repoFilesUploaded} ta fayl repoga")
                    if (stats.releaseFilesUploaded > 0) {
                        append(", ${stats.releaseFilesUploaded} ta katta fayl/qism Release ga")
                    }
                    append(" (${formatBytes(totalBytes)}, ${durationSec}s)")
                }

                appendLog(LogLevel.SUCCESS, "Muvaffaqiyatli yuklandi! $summaryDetail")
                if (stats.releaseHtmlUrl != null) {
                    appendLog(LogLevel.INFO, "Katta fayllar Release manzili: ${stats.releaseHtmlUrl}")
                }

                ApkBuildForegroundService.stop(appContext)
                if (notificationsEnabledCache) {
                    BuildNotificationHelper.showResultNotification(
                        context = appContext,
                        isSuccess = true,
                        appName = cleanRepo,
                        detailText = "Fayllar GitHub'ga yuklandi! $summaryDetail"
                    )
                }

                _sessionState.update {
                    it.copy(
                        phase = BuildPhase.READY,
                        workMode = WorkMode.FILE_UPLOAD,
                        animatedStatusTitle = "Barcha fayllar GitHub'ga yuklandi!",
                        animatedStatusDetail = summaryDetail,
                        progress = 1f,
                        uploadRepoFilesCount = stats.repoFilesUploaded,
                        uploadReleaseFilesCount = stats.releaseFilesUploaded,
                        activeRepoUrl = repoInfo.htmlUrl,
                        activeReleaseUrl = stats.releaseHtmlUrl,
                        latestReadyApkPath = null,
                        errorMessage = null
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                handleFailure(cleanRepo, WorkMode.FILE_UPLOAD, e)
            } finally {
                if (createdStaging) {
                    runCatching { stagingRoot.deleteRecursively() }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Core Unlimited Streaming Upload Engine (Batched Git Blobs + Release Assets + Multi-GB Chunking)
    // -------------------------------------------------------------------------
    private data class UploadStats(
        val repoFilesUploaded: Int,
        val releaseFilesUploaded: Int,
        val lastCommitSha: String?,
        val releaseHtmlUrl: String?
    )

    private suspend fun uploadItemsUnlimited(
        api: GitHubApiService,
        streamingClient: OkHttpClient,
        owner: String,
        repo: String,
        branch: String,
        initialHeadSha: String,
        items: List<UploadSourceItem>,
        workMode: WorkMode,
        progressStart: Float,
        progressEnd: Float,
        commitMessagePrefix: String
    ): UploadStats {
        val totalFiles = items.size
        val totalBytes = items.sumOf { it.sizeBytes.coerceAtLeast(1L) }.coerceAtLeast(1L)
        var bytesFinishedBeforeCurrent = 0L
        var currentHeadSha = initialHeadSha
        var repoFilesCount = 0
        var releaseAssetsCount = 0
        var activeRelease: GitHubReleaseItem? = null

        val pendingTreeBatch = mutableListOf<GitTreeEntryInput>()
        val batchSize = 50 // Commit every 50 files to avoid huge API payloads and save progress incrementally

        suspend fun flushBatch(batchIndex: Int) {
            if (pendingTreeBatch.isEmpty()) return
            val batchCopy = pendingTreeBatch.toList()
            pendingTreeBatch.clear()

            val headCommitResp = retryGitHubCall("Commit info") {
                api.getGitCommit(owner, repo, currentHeadSha)
            }
            val baseTreeSha = headCommitResp.body()?.tree?.sha

            appendLog(LogLevel.GIT, "Git commit yaratilmoqda (${batchCopy.size} ta fayl)...")
            val treeResp = retryGitHubCall("Git tree yaratish") {
                api.createTree(
                    owner = owner,
                    repo = repo,
                    request = CreateTreeRequest(baseTree = baseTreeSha, tree = batchCopy)
                )
            }
            val newTreeSha = treeResp.body()?.sha
                ?: throw IllegalStateException("Git tree SHA olinmadi.")

            val commitResp = retryGitHubCall("Git commit yaratish") {
                api.createCommit(
                    owner = owner,
                    repo = repo,
                    request = CreateCommitRequest(
                        message = if (batchIndex > 1) "$commitMessagePrefix (batch #$batchIndex)" else commitMessagePrefix,
                        tree = newTreeSha,
                        parents = listOf(currentHeadSha)
                    )
                )
            }
            val newCommitSha = commitResp.body()?.sha
                ?: throw IllegalStateException("Git commit SHA olinmadi.")

            retryGitHubCall("Branch yangilash") {
                api.updateBranchRef(
                    owner = owner,
                    repo = repo,
                    branch = branch,
                    request = UpdateRefRequest(sha = newCommitSha, force = true)
                )
            }
            currentHeadSha = newCommitSha
            appendLog(LogLevel.SUCCESS, "Commit saqlandi: ${newCommitSha.take(7)} (${batchCopy.size} fayl)")
        }

        var batchNumber = 0
        for ((idx, item) in items.withIndex()) {
            val fileNum = idx + 1
            val rawSize = item.sizeBytes.coerceAtLeast(0L)

            if (rawSize >= ZipProjectInspector.GITHUB_BLOB_SAFE_LIMIT_BYTES) {
                // Large file (>= 95 MB): stream directly to GitHub Release (auto-splitting if > 1.9 GB)
                val release = activeRelease ?: ensureUploadRelease(api, owner, repo).also {
                    activeRelease = it
                }
                val chunkLimit = RELEASE_CHUNK_LIMIT_BYTES
                val partsCount = if (rawSize > SINGLE_RELEASE_ASSET_LIMIT_BYTES) {
                    ((rawSize + chunkLimit - 1L) / chunkLimit).toInt()
                } else {
                    1
                }

                if (partsCount > 1) {
                    appendLog(
                        LogLevel.WARN,
                        "Katta fayl (${formatBytes(rawSize)}) $partsCount ta qismga bo'lib GitHub Release ga yuklanmoqda: ${item.relativePath}"
                    )
                } else {
                    appendLog(
                        LogLevel.GIT,
                        "Katta fayl (${formatBytes(rawSize)}) GitHub Release ga oqimli yuklanmoqda: ${item.relativePath}"
                    )
                }

                var offset = 0L
                for (part in 1..partsCount) {
                    val sliceLen = if (partsCount == 1) rawSize else minOf(chunkLimit, rawSize - offset)
                    val baseAssetName = item.relativePath.substringAfterLast('/')
                    val assetName = if (partsCount == 1) {
                        baseAssetName
                    } else {
                        String.format(Locale.US, "%s.part%03d", baseAssetName, part)
                    }

                    val partStartBytes = bytesFinishedBeforeCurrent + offset
                    var lastReportMs = 0L
                    uploadReleaseAssetStreaming(
                        streamingClient = streamingClient,
                        release = release,
                        assetName = assetName,
                        offsetBytes = offset,
                        sliceLengthBytes = sliceLen,
                        openStream = { openItemStream(item) },
                        onProgress = { writtenInSlice ->
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 450L || writtenInSlice == sliceLen) {
                                lastReportMs = now
                                val globalBytes = (partStartBytes + writtenInSlice).coerceAtMost(totalBytes)
                                val frac = progressStart + (globalBytes.toFloat() / totalBytes.toFloat()) * (progressEnd - progressStart)
                                val partTag = if (partsCount > 1) " (qism $part/$partsCount)" else ""
                                updatePhase(
                                    phase = BuildPhase.UPLOADING_FILES,
                                    workMode = workMode,
                                    title = "Katta fayl yuklanmoqda ($fileNum/$totalFiles)$partTag",
                                    detail = "$assetName • ${formatBytes(globalBytes)} / ${formatBytes(totalBytes)}",
                                    progress = frac,
                                    uploadDone = fileNum,
                                    uploadTotal = totalFiles,
                                    uploadedBytes = globalBytes,
                                    totalUploadBytes = totalBytes
                                )
                            }
                        }
                    )
                    offset += sliceLen
                    releaseAssetsCount++
                    appendLog(LogLevel.SUCCESS, "Release yuklandi [$fileNum/$totalFiles]: $assetName (${formatBytes(sliceLen)})")
                }
            } else {
                // Normal repo file (< 95 MB): stream Base64 JSON straight from disk/URI (ZERO RAM buffering!)
                var lastReportMs = 0L
                val sha = uploadBlobStreamingWithRetry(
                    streamingClient = streamingClient,
                    owner = owner,
                    repo = repo,
                    item = item,
                    onRawProgress = { rawReadSoFar ->
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 350L || rawReadSoFar >= rawSize) {
                            lastReportMs = now
                            val globalBytes = (bytesFinishedBeforeCurrent + rawReadSoFar).coerceAtMost(totalBytes)
                            val frac = progressStart + (globalBytes.toFloat() / totalBytes.toFloat()) * (progressEnd - progressStart)
                            updatePhase(
                                phase = BuildPhase.UPLOADING_FILES,
                                workMode = workMode,
                                title = "Fayllar yuklanmoqda ($fileNum/$totalFiles)",
                                detail = "${item.relativePath} • ${formatBytes(globalBytes)} / ${formatBytes(totalBytes)}",
                                progress = frac,
                                uploadDone = fileNum,
                                uploadTotal = totalFiles,
                                uploadedBytes = globalBytes,
                                totalUploadBytes = totalBytes
                            )
                        }
                    }
                )

                val mode = if (item.isExecutable) "100755" else "100644"
                pendingTreeBatch.add(
                    GitTreeEntryInput(
                        path = item.relativePath,
                        mode = mode,
                        type = "blob",
                        sha = sha
                    )
                )
                repoFilesCount++

                if (fileNum == 1 || fileNum % 10 == 0 || fileNum == totalFiles || rawSize >= 5L * 1024L * 1024L) {
                    appendLog(LogLevel.GIT, "Yuklandi [$fileNum/$totalFiles]: ${item.relativePath} (${formatBytes(rawSize)})")
                }

                if (pendingTreeBatch.size >= batchSize) {
                    batchNumber++
                    flushBatch(batchNumber)
                }
            }

            bytesFinishedBeforeCurrent += rawSize
        }

        if (pendingTreeBatch.isNotEmpty()) {
            batchNumber++
            flushBatch(batchNumber)
        }

        return UploadStats(
            repoFilesUploaded = repoFilesCount,
            releaseFilesUploaded = releaseAssetsCount,
            lastCommitSha = currentHeadSha,
            releaseHtmlUrl = activeRelease?.htmlUrl
        )
    }

    private suspend fun uploadBlobStreamingWithRetry(
        streamingClient: OkHttpClient,
        owner: String,
        repo: String,
        item: UploadSourceItem,
        onRawProgress: (Long) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val url = "https://api.github.com/repos/$owner/$repo/git/blobs"
        var lastError: Throwable? = null

        for (attempt in 1..MAX_RETRIES) {
            try {
                var attemptBytes = 0L
                val body = StreamingGitBlobRequestBody(
                    rawSizeBytes = item.sizeBytes,
                    openStream = { openItemStream(item) },
                    onProgressDelta = { delta ->
                        attemptBytes += delta
                        onRawProgress(attemptBytes)
                    }
                )
                val request = Request.Builder()
                    .url(url)
                    .post(body)
                    .build()

                streamingClient.newCall(request).execute().use { resp ->
                    val respBody = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val sha = JSONObject(respBody).optString("sha")
                        if (sha.isNotBlank()) return@withContext sha
                        throw IOException("GitHub blob SHA bo'sh qaytdi: ${item.relativePath}")
                    }

                    val code = resp.code
                    if ((code == 403 || code == 429) && attempt < MAX_RETRIES) {
                        val waitSec = parseRetryAfterSeconds(resp.header("Retry-After"), resp.header("X-RateLimit-Reset"), attempt)
                        appendLog(LogLevel.WARN, "GitHub tezlik cheklovi ($code). ${waitSec}s kutilib qayta yuklanmoqda: ${item.relativePath}")
                        delay(waitSec * 1000L)
                        lastError = IOException("HTTP $code: $respBody")
                    } else if (code in 500..599 && attempt < MAX_RETRIES) {
                        val waitSec = (attempt * 3L)
                        appendLog(LogLevel.WARN, "Server xatosi ($code). ${waitSec}s dan keyin qayta urinish ($attempt/$MAX_RETRIES): ${item.relativePath}")
                        delay(waitSec * 1000L)
                        lastError = IOException("HTTP $code: $respBody")
                    } else {
                        throw IllegalStateException("Fayl yuklanmadi (${item.relativePath}): HTTP $code $respBody")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                lastError = e
                if (attempt >= MAX_RETRIES) break
                val waitSec = (attempt * 3L)
                appendLog(LogLevel.WARN, "Tarmoq xatosi (${e.message}). ${waitSec}s dan keyin qayta urinish ($attempt/$MAX_RETRIES): ${item.relativePath}")
                delay(waitSec * 1000L)
            }
        }

        throw IllegalStateException("Fayl yuklanmadi (${item.relativePath}): ${lastError?.message ?: "noma'lum xato"}")
    }

    private suspend fun ensureUploadRelease(
        api: GitHubApiService,
        owner: String,
        repo: String
    ): GitHubReleaseItem {
        val tag = "uploads-latest"
        val existing = api.getReleaseByTag(owner, repo, tag)
        if (existing.isSuccessful && existing.body() != null) {
            return existing.body()!!
        }
        val created = retryGitHubCall("GitHub Release yaratish") {
            api.createRelease(
                owner = owner,
                repo = repo,
                request = CreateReleaseRequest(
                    tagName = tag,
                    name = "Uploaded Large Files",
                    body = "Katta hajmli fayllar APK Forge orqali oqimli yuklandi."
                )
            )
        }
        return created.body() ?: throw IllegalStateException("Katta fayllar uchun Release yaratib bo'lmadi.")
    }

    private suspend fun uploadReleaseAssetStreaming(
        streamingClient: OkHttpClient,
        release: GitHubReleaseItem,
        assetName: String,
        offsetBytes: Long,
        sliceLengthBytes: Long,
        openStream: () -> InputStream,
        onProgress: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val template = release.uploadUrl
            ?: throw IllegalStateException("Release upload_url topilmadi.")
        val baseUploadUrl = template.substringBefore('{')
        val safeAssetName = sanitizeAssetName(assetName)
        val encodedName = URLEncoder.encode(safeAssetName, "UTF-8").replace("+", "%20")
        val targetUrl = "$baseUploadUrl?name=$encodedName"

        var lastError: Throwable? = null
        for (attempt in 1..MAX_RETRIES) {
            try {
                val requestBody = StreamingBinarySliceRequestBody(
                    mediaTypeString = "application/octet-stream",
                    offsetBytes = offsetBytes,
                    sliceLengthBytes = sliceLengthBytes,
                    openStream = openStream,
                    onProgressBytes = onProgress
                )
                val req = Request.Builder()
                    .url(targetUrl)
                    .post(requestBody)
                    .build()

                streamingClient.newCall(req).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        return@withContext
                    }
                    val code = resp.code
                    if (code == 422 && respText.contains("already_exists", ignoreCase = true)) {
                        // Retry with unique timestamp suffix
                        val renamed = "${System.currentTimeMillis()}_$safeAssetName"
                        val enc2 = URLEncoder.encode(renamed, "UTF-8").replace("+", "%20")
                        val req2 = Request.Builder().url("$baseUploadUrl?name=$enc2").post(
                            StreamingBinarySliceRequestBody(
                                mediaTypeString = "application/octet-stream",
                                offsetBytes = offsetBytes,
                                sliceLengthBytes = sliceLengthBytes,
                                openStream = openStream,
                                onProgressBytes = onProgress
                            )
                        ).build()
                        streamingClient.newCall(req2).execute().use { r2 ->
                            if (r2.isSuccessful) return@withContext
                            throw IllegalStateException("Release asset yuklanmadi ($renamed): HTTP ${r2.code}")
                        }
                    }
                    if ((code == 403 || code == 429 || code in 500..599) && attempt < MAX_RETRIES) {
                        val waitSec = parseRetryAfterSeconds(resp.header("Retry-After"), resp.header("X-RateLimit-Reset"), attempt)
                        appendLog(LogLevel.WARN, "Release yuklash xatosi ($code). ${waitSec}s dan keyin qayta urinish...")
                        delay(waitSec * 1000L)
                        lastError = IOException("HTTP $code: $respText")
                    } else {
                        throw IllegalStateException("Release asset yuklanmadi ($assetName): HTTP $code $respText")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                lastError = e
                if (attempt >= MAX_RETRIES) break
                delay(attempt * 4000L)
            }
        }
        throw IllegalStateException("Release asset yuklanmadi ($assetName): ${lastError?.message ?: "xatolik"}")
    }

    private fun openItemStream(item: UploadSourceItem): InputStream {
        return when (item) {
            is UploadSourceItem.DiskFile -> FileInputStream(item.file)
            is UploadSourceItem.ContentUri -> appContext.contentResolver.openInputStream(item.uri)
                ?: throw IOException("Fayl oqimini ochib bo'lmadi: ${item.relativePath}")
        }
    }

    private fun resolveUriSizeFallback(uri: Uri): Long {
        return runCatching {
            appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
        }.getOrDefault(0L).coerceAtLeast(0L)
    }

    private fun sanitizeAssetName(name: String): String {
        return name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "asset.bin" }
    }

    private fun parseRetryAfterSeconds(
        retryAfterHeader: String?,
        rateLimitResetHeader: String?,
        attempt: Int
    ): Long {
        retryAfterHeader?.toLongOrNull()?.let { return it.coerceIn(2L, 65L) }
        rateLimitResetHeader?.toLongOrNull()?.let { resetEpoch ->
            val diff = resetEpoch - (System.currentTimeMillis() / 1000L)
            if (diff in 1L..65L) return diff
        }
        return (attempt * 4L).coerceIn(3L, 20L)
    }

    private suspend fun <T> retryGitHubCall(
        label: String,
        call: suspend () -> retrofit2.Response<T>
    ): retrofit2.Response<T> {
        var lastCode = 0
        var lastErr = ""
        for (attempt in 1..MAX_RETRIES) {
            try {
                val resp = call()
                if (resp.isSuccessful) return resp
                lastCode = resp.code()
                lastErr = resp.errorBody()?.string().orEmpty()
                if ((lastCode == 403 || lastCode == 429 || lastCode in 500..599) && attempt < MAX_RETRIES) {
                    val waitSec = parseRetryAfterSeconds(
                        resp.headers()["Retry-After"],
                        resp.headers()["X-RateLimit-Reset"],
                        attempt
                    )
                    appendLog(LogLevel.WARN, "$label xatosi ($lastCode). ${waitSec}s kutilmoqda...")
                    delay(waitSec * 1000L)
                } else {
                    throw IllegalStateException("$label xatosi (HTTP $lastCode): $lastErr")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                if (attempt >= MAX_RETRIES) {
                    throw IllegalStateException("$label tarmoq xatosi: ${e.message}")
                }
                delay(attempt * 2500L)
            }
        }
        throw IllegalStateException("$label xatosi (HTTP $lastCode): $lastErr")
    }

    private suspend fun verifyGitHubUser(api: GitHubApiService, enteredUser: String): String {
        val userResp = retryGitHubCall("Autentifikatsiya") { api.getAuthenticatedUser() }
        val authedUser = userResp.body()
            ?: throw IllegalStateException("GitHub foydalanuvchi ma'lumoti olinmadi.")
        val owner = authedUser.login
        if (!owner.equals(enteredUser, ignoreCase = true)) {
            appendLog(LogLevel.WARN, "Username '$enteredUser', token esa '@$owner' ga tegishli. '@$owner' ishlatiladi.")
        } else {
            appendLog(LogLevel.SUCCESS, "GitHub'ga ulandi: @$owner")
        }
        return owner
    }

    private suspend fun ensureRepository(
        api: GitHubApiService,
        owner: String,
        repoName: String,
        isPrivate: Boolean
    ): GitHubRepoResponse {
        val existing = api.getRepository(owner, repoName)
        if (existing.isSuccessful && existing.body() != null) {
            appendLog(LogLevel.WARN, "'$owner/$repoName' repositorysi allaqachon mavjud — yangilanadi.")
            return existing.body()!!
        }

        val createResp = api.createRepository(
            CreateRepoRequest(
                name = repoName,
                description = "Uploaded via APK Forge",
                private = isPrivate,
                autoInit = true
            )
        )
        if (!createResp.isSuccessful || createResp.body() == null) {
            val err = createResp.errorBody()?.string().orEmpty()
            throw IllegalStateException("Repository yaratib bo'lmadi (HTTP ${createResp.code()}): $err")
        }
        return createResp.body()!!
    }

    private suspend fun ensureInitialHeadCommit(
        api: GitHubApiService,
        owner: String,
        repo: String,
        branch: String
    ): String {
        repeat(10) { attempt ->
            val refResp = api.getBranchRef(owner, repo, branch)
            if (refResp.isSuccessful && refResp.body() != null) {
                return refResp.body()!!.refObject.sha
            }
            if (attempt == 3) {
                appendLog(LogLevel.GIT, "Bo'sh repositoryga boshlang'ich README.md qo'shilmoqda...")
                val readmeB64 = Base64.encodeToString("# $repo\n".toByteArray(), Base64.NO_WRAP)
                api.putFileContent(
                    owner = owner,
                    repo = repo,
                    path = "README.md",
                    request = PutFileContentRequest(
                        message = "Initial commit",
                        content = readmeB64,
                        branch = branch
                    )
                )
            }
            delay(800)
        }
        throw IllegalStateException("Repository branch ($branch) tayyor bo'lmadi.")
    }

    private suspend fun waitForWorkflowRun(
        api: GitHubApiService,
        owner: String,
        repo: String,
        commitSha: String,
        branch: String,
        workflowFileName: String
    ): WorkflowRunItem {
        var dispatchedManually = false
        repeat(30) { attempt ->
            val runsResp = api.getWorkflowRuns(owner, repo, perPage = 10)
            if (runsResp.isSuccessful && runsResp.body() != null) {
                val runs = runsResp.body()!!.workflowRuns
                val matched = runs.firstOrNull { it.headSha == commitSha } ?: runs.firstOrNull()
                if (matched != null) {
                    return matched
                }
            }
            if (attempt == 4 && !dispatchedManually) {
                dispatchedManually = true
                appendLog(LogLevel.BUILD, "Workflow qo'lda trigger qilinmoqda ($workflowFileName)...")
                runCatching {
                    api.dispatchWorkflow(
                        owner = owner,
                        repo = repo,
                        workflowId = workflowFileName,
                        request = WorkflowDispatchRequest(ref = branch)
                    )
                }
            }
            delay(3000)
        }
        throw IllegalStateException("GitHub Actions workflow ishga tushmadi. Token 'workflow' ruxsatiga ega ekanligini tekshiring.")
    }

    private suspend fun monitorWorkflowRunUntilDone(
        api: GitHubApiService,
        owner: String,
        repo: String,
        runId: Long,
        targetBadge: String
    ): WorkflowRunItem {
        val reportedSteps = mutableSetOf<String>()
        var lastRunStatus = ""
        repeat(240) { tick ->
            val runResp = api.getWorkflowRun(owner, repo, runId)
            val run = runResp.body()
            if (run != null) {
                val status = run.status.orEmpty()
                if (status != lastRunStatus) {
                    lastRunStatus = status
                    appendLog(LogLevel.BUILD, "GitHub Actions holati: $status")
                }

                val jobsResp = api.getWorkflowJobs(owner, repo, runId)
                val jobs = jobsResp.body()?.jobs.orEmpty()
                var totalSteps = 0
                var completedSteps = 0

                for (job in jobs) {
                    for (step in job.steps) {
                        totalSteps++
                        if (step.status == "completed") completedSteps++
                        val key = "${job.id}:${step.number}:${step.status}:${step.conclusion}"
                        if (reportedSteps.add(key)) {
                            when (step.status) {
                                "in_progress" -> {
                                    appendLog(LogLevel.BUILD, "[Bosqich ${step.number}] ${step.name} — bajarilmoqda...")
                                    updatePhase(
                                        phase = BuildPhase.BUILDING_ON_GITHUB,
                                        workMode = WorkMode.MOBILE_APP,
                                        title = "$targetBadge yigʻilmoqda: ${step.name}",
                                        detail = "GitHub Actions ($completedSteps/${totalSteps.coerceAtLeast(1)} bosqich)",
                                        progress = 0.62f + (completedSteps.toFloat() / totalSteps.coerceAtLeast(1)) * 0.22f
                                    )
                                }
                                "completed" -> {
                                    val level = if (step.conclusion == "failure") LogLevel.ERROR else LogLevel.SUCCESS
                                    appendLog(level, "[Bosqich ${step.number}] ${step.name} -> ${step.conclusion ?: "done"}")
                                }
                            }
                        }
                    }
                }

                if (status == "completed") {
                    return run
                }
            }
            delay(if (tick < 6) 3000L else 4500L)
        }
        throw IllegalStateException("GitHub Actions build kutish vaqti tugadi.")
    }

    /**
     * Streams the built artifact directly onto disk in [targetDir] using a 64 KB buffer (zero OOM).
     */
    private suspend fun downloadBuiltArtifactToFile(
        api: GitHubApiService,
        token: String,
        owner: String,
        repo: String,
        runId: Long,
        targetDir: File
    ): Pair<String?, File> = withContext(Dispatchers.IO) {
        val artifactsResp = api.getRunArtifacts(owner, repo, runId)
        val artifacts = artifactsResp.body()?.artifacts.orEmpty().filter { !it.expired }
        if (artifacts.isNotEmpty()) {
            val target = artifacts.firstOrNull {
                val n = it.name.lowercase(Locale.US)
                n.contains("apk") || n.contains("exe") || n.contains("windows") ||
                    n.contains("build") || n.contains("output") || n.contains("release")
            } ?: artifacts.first()

            appendLog(
                LogLevel.INFO,
                "Artifact topildi: '${target.name}' (${formatBytes(target.sizeInBytes)}). Diskka yuklab olinmoqda..."
            )
            val destFile = File(targetDir, sanitizeAssetName("${target.name}.zip"))
            val noRedirectClient = GitHubClientFactory.createNoRedirectAuthClient(token)
            val initReq = Request.Builder().url(target.archiveDownloadUrl).build()
            val redirectUrl = noRedirectClient.newCall(initReq).execute().use { resp ->
                if (resp.code in 300..399) {
                    resp.header("Location")
                } else if (resp.isSuccessful && resp.body != null) {
                    streamBodyToFile(resp.body!!, destFile)
                    return@withContext "${target.name}.zip" to destFile
                } else {
                    throw IllegalStateException("Artifact yuklab olish xatosi: HTTP ${resp.code}")
                }
            } ?: throw IllegalStateException("GitHub artifact redirect manzili olinmadi.")

            val plainClient = GitHubClientFactory.createPlainDownloadClient()
            plainClient.newCall(Request.Builder().url(redirectUrl).build()).execute().use { dlResp ->
                if (!dlResp.isSuccessful || dlResp.body == null) {
                    throw IllegalStateException("Artifact oqimi yuklanmadi: HTTP ${dlResp.code}")
                }
                streamBodyToFile(dlResp.body!!, destFile)
                return@withContext "${target.name}.zip" to destFile
            }
        }

        // Fallback: check GitHub Releases for any built asset
        val releases = api.getReleases(owner, repo).body().orEmpty()
        val allAssets = releases.flatMap { it.assets }
        val preferredExts = listOf(".apk", ".exe", ".msi", ".aab", ".jar", ".dmg", ".deb", ".appimage", ".zip")
        val asset = allAssets.firstOrNull { item ->
            preferredExts.any { ext -> item.name.endsWith(ext, ignoreCase = true) }
        } ?: allAssets.firstOrNull()

        if (asset != null) {
            appendLog(LogLevel.INFO, "Release fayli topildi: ${asset.name}. Diskka yuklab olinmoqda...")
            val destFile = File(targetDir, sanitizeAssetName(asset.name))
            val plainClient = GitHubClientFactory.createPlainDownloadClient()
            plainClient.newCall(Request.Builder().url(asset.browserDownloadUrl).build()).execute().use { resp ->
                if (resp.isSuccessful && resp.body != null) {
                    streamBodyToFile(resp.body!!, destFile)
                    return@withContext asset.name to destFile
                }
            }
        }

        throw IllegalStateException("Build muvaffaqiyatli tugadi, lekin GitHub'da yuklab olish uchun tayyor fayl topilmadi.")
    }

    private fun streamBodyToFile(body: okhttp3.ResponseBody, destFile: File) {
        val totalLen = body.contentLength()
        var downloaded = 0L
        var lastLoggedPct = -10
        val buf = ByteArray(64 * 1024)
        body.byteStream().use { input ->
            FileOutputStream(destFile).buffered(64 * 1024).use { output ->
                var read = input.read(buf)
                while (read != -1) {
                    output.write(buf, 0, read)
                    downloaded += read
                    if (totalLen > 0) {
                        val pct = ((downloaded * 100) / totalLen).toInt()
                        if (pct >= lastLoggedPct + 25) {
                            lastLoggedPct = pct
                            appendLog(LogLevel.INFO, "Yuklab olinmoqda: $pct% (${formatBytes(downloaded)})")
                        }
                    }
                    read = input.read(buf)
                }
            }
        }
    }

    private fun validateInputs(
        cleanUser: String,
        cleanToken: String,
        cleanRepo: String,
        workMode: WorkMode
    ): Boolean {
        if (cleanUser.isBlank() || cleanToken.isBlank() || cleanRepo.isBlank()) {
            appendLog(LogLevel.ERROR, "GitHub Username, Token va Repository nomini to'liq kiriting.")
            _sessionState.update {
                it.copy(
                    phase = BuildPhase.FAILED,
                    workMode = workMode,
                    animatedStatusTitle = "Ma'lumotlar to'liq emas",
                    animatedStatusDetail = "Username, Token va Repository nomini kiriting.",
                    errorMessage = "Maydonlar to'liq to'ldirilmagan."
                )
            }
            return false
        }
        return true
    }

    private fun handleFailure(repoName: String, workMode: WorkMode, e: Exception) {
        val msg = e.message ?: "Noma'lum xatolik yuz berdi."
        appendLog(LogLevel.ERROR, "Xatolik: $msg")
        ApkBuildForegroundService.stop(appContext)
        if (notificationsEnabledCache) {
            BuildNotificationHelper.showResultNotification(
                context = appContext,
                isSuccess = false,
                appName = repoName,
                detailText = msg
            )
        }
        _sessionState.update {
            it.copy(
                phase = BuildPhase.FAILED,
                workMode = workMode,
                animatedStatusTitle = "Jarayon to'xtadi (xatolik)",
                animatedStatusDetail = msg,
                progress = 0f,
                errorMessage = msg
            )
        }
    }

    private fun updatePhase(
        phase: BuildPhase,
        workMode: WorkMode,
        title: String,
        detail: String,
        progress: Float,
        uploadDone: Int = _sessionState.value.uploadDone,
        uploadTotal: Int = _sessionState.value.uploadTotal,
        uploadedBytes: Long = _sessionState.value.uploadedBytes,
        totalUploadBytes: Long = _sessionState.value.totalUploadBytes
    ) {
        _sessionState.update {
            it.copy(
                phase = phase,
                workMode = workMode,
                animatedStatusTitle = title,
                animatedStatusDetail = detail,
                progress = progress.coerceIn(0f, 1f),
                uploadDone = uploadDone,
                uploadTotal = uploadTotal,
                uploadedBytes = uploadedBytes,
                totalUploadBytes = totalUploadBytes,
                errorMessage = null
            )
        }
        if (notificationsEnabledCache && phase.isRunning) {
            val pct = (progress * 100).toInt().coerceIn(0, 100)
            BuildNotificationHelper.updateProgressNotification(
                context = appContext,
                statusText = title,
                progressPercent = pct,
                indeterminate = pct <= 5
            )
        }
    }

    fun appendLog(level: LogLevel, message: String) {
        val line = TerminalLogLine(
            id = logIdCounter.getAndIncrement(),
            timestamp = timeFormatter.format(Date()),
            level = level,
            message = message
        )
        _logs.update { current -> (current + line).takeLast(400) }
    }

    private fun sanitizeRepoName(input: String): String {
        return input
            .replace(Regex("\\s+"), "-")
            .replace(Regex("[^A-Za-z0-9._-]"), "")
            .trim('-', '.')
    }

    companion object {
        private const val MAX_RETRIES = 4
        private const val SINGLE_RELEASE_ASSET_LIMIT_BYTES: Long = 1950L * 1024L * 1024L // 1.95 GB (GitHub limit 2 GB)
        private const val RELEASE_CHUNK_LIMIT_BYTES: Long = 1800L * 1024L * 1024L // 1.8 GB per split part

        fun formatBytes(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
            val gb = mb / 1024.0
            return String.format(Locale.US, "%.2f GB", gb)
        }
    }
}
