package com.example.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ApkForgeApplication
import com.example.data.local.BuiltApkEntity
import com.example.data.model.BuildSessionState
import com.example.data.model.LogLevel
import com.example.data.model.SelectedUploadItemInfo
import com.example.data.model.TargetOverride
import com.example.data.model.TerminalLogLine
import com.example.data.model.WorkMode
import com.example.data.model.ZipProjectSummary
import com.example.domain.ApkStorageHelper
import com.example.domain.GitHubBuildCoordinator
import com.example.domain.ZipProjectInspector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class CreateApkUiState(
    val workMode: WorkMode = WorkMode.MOBILE_APP,
    val githubUsername: String = "",
    val githubToken: String = "",
    val repoName: String = "",
    val isPrivateRepo: Boolean = false,
    val notificationsEnabled: Boolean = true,
    val targetOverride: TargetOverride = TargetOverride.AUTO,
    val selectedZipUri: Uri? = null,
    val zipSummary: ZipProjectSummary? = null,
    val isInspectingZip: Boolean = false,
    val zipInspectError: String? = null,
    val selectedUploadItems: List<SelectedUploadItemInfo> = emptyList(),
    val isQueryingUploadItems: Boolean = false,
    val unpackZipInUploadMode: Boolean = true
)

class ApkForgeViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as ApkForgeApplication
    private val apkRepository = app.apkRepository
    private val prefsRepository = app.preferencesRepository
    private val coordinator = app.buildCoordinator

    private val _uiState = MutableStateFlow(CreateApkUiState())
    val uiState: StateFlow<CreateApkUiState> = _uiState.asStateFlow()

    val buildSessionState: StateFlow<BuildSessionState> = coordinator.sessionState
    val terminalLogs: StateFlow<List<TerminalLogLine>> = coordinator.logs

    val builtApks: StateFlow<List<BuiltApkEntity>> = apkRepository.allBuiltApks
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    init {
        viewModelScope.launch {
            val initial = prefsRepository.settingsFlow.first()
            _uiState.update {
                it.copy(
                    githubUsername = initial.githubUsername,
                    githubToken = initial.githubToken,
                    repoName = initial.lastRepoName,
                    isPrivateRepo = initial.isPrivateRepo,
                    notificationsEnabled = initial.notificationsEnabled
                )
            }
        }
    }

    fun onWorkModeChange(mode: WorkMode) {
        if (_uiState.value.workMode == mode || buildSessionState.value.phase.isRunning) return
        _uiState.update { it.copy(workMode = mode) }
        coordinator.appendLog(
            LogLevel.INFO,
            if (mode == WorkMode.MOBILE_APP) {
                "Usul o'zgartirildi: Mobil ilova (ZIP ochiladi, GitHub APK/EXE yaratadi)."
            } else {
                "Usul o'zgartirildi: Fayl yuklash (build qilinmaydi, cheksiz MB/GB fayl yuklash)."
            }
        )
    }

    fun onUsernameChange(value: String) {
        _uiState.update { it.copy(githubUsername = value) }
    }

    fun onTokenChange(value: String) {
        _uiState.update { it.copy(githubToken = value) }
    }

    fun onRepoNameChange(value: String) {
        _uiState.update { it.copy(repoName = value) }
    }

    fun onPrivateRepoChange(isPrivate: Boolean) {
        _uiState.update { it.copy(isPrivateRepo = isPrivate) }
    }

    fun onNotificationsToggle(enabled: Boolean) {
        _uiState.update { it.copy(notificationsEnabled = enabled) }
        viewModelScope.launch {
            prefsRepository.setNotificationsEnabled(enabled)
        }
        coordinator.appendLog(
            LogLevel.INFO,
            if (enabled) "Bildirishnomalar yoqildi." else "Bildirishnomalar o'chirildi (fonda jimgina ishlaydi)."
        )
    }

    fun onTargetOverrideChange(override: TargetOverride) {
        if (_uiState.value.targetOverride == override) return
        _uiState.update { it.copy(targetOverride = override) }
        val existingUri = _uiState.value.selectedZipUri
        if (existingUri != null) {
            inspectSelectedZip(existingUri, override)
        }
    }

    fun onZipSelected(uri: Uri) {
        inspectSelectedZip(uri, _uiState.value.targetOverride)
    }

    private fun inspectSelectedZip(uri: Uri, override: TargetOverride) {
        _uiState.update {
            it.copy(
                selectedZipUri = uri,
                isInspectingZip = true,
                zipInspectError = null,
                zipSummary = null
            )
        }
        coordinator.appendLog(LogLevel.INFO, "Tanlangan ZIP fayl diskga ochilib tahlil qilinmoqda...")

        viewModelScope.launch {
            try {
                val summary = ZipProjectInspector.inspectZipToDisk(
                    context = app,
                    uri = uri,
                    fallbackRepoName = _uiState.value.repoName,
                    targetOverride = override
                )
                val suggestedRepo = _uiState.value.repoName.ifBlank {
                    summary.detectedAppName
                        .lowercase()
                        .replace(Regex("\\s+"), "-")
                        .replace(Regex("[^a-z0-9-]"), "")
                        .trim('-')
                        .ifBlank { "my-project" }
                }
                _uiState.update {
                    it.copy(
                        isInspectingZip = false,
                        zipSummary = summary,
                        repoName = suggestedRepo,
                        zipInspectError = null
                    )
                }
                val largeNote = if (summary.largeFilesCount > 0) {
                    " • ${summary.largeFilesCount} ta katta fayl Release ga yuboriladi"
                } else {
                    ""
                }
                coordinator.appendLog(
                    LogLevel.SUCCESS,
                    "ZIP tayyor: '${summary.sourceFileName}' (${summary.fileCount} fayl, ${GitHubBuildCoordinator.formatBytes(summary.totalSizeBytes)}) • ${summary.detectedBuildType.displayLabel}$largeNote"
                )
            } catch (e: Exception) {
                val err = e.message ?: "ZIP faylini o'qishda xatolik."
                _uiState.update {
                    it.copy(
                        isInspectingZip = false,
                        zipSummary = null,
                        zipInspectError = err
                    )
                }
                coordinator.appendLog(LogLevel.ERROR, err)
            }
        }
    }

    fun onUploadFilesSelected(uris: List<Uri>) {
        if (uris.isEmpty()) return
        _uiState.update { it.copy(isQueryingUploadItems = true) }

        viewModelScope.launch {
            val queried = withContext(Dispatchers.IO) {
                uris.map { uri -> ZipProjectInspector.queryUriInfo(app, uri) }
            }
            val current = _uiState.value.selectedUploadItems
            val existingKeys = current.map { it.uri.toString() }.toHashSet()
            val merged = current + queried.filter { existingKeys.add(it.uri.toString()) }
            val suggestedRepo = _uiState.value.repoName.ifBlank {
                merged.firstOrNull()?.displayName
                    ?.substringBeforeLast('.')
                    ?.lowercase()
                    ?.replace(Regex("\\s+"), "-")
                    ?.replace(Regex("[^a-z0-9-]"), "")
                    ?.trim('-')
                    ?.ifBlank { "my-files" }
                    .orEmpty()
            }
            _uiState.update {
                it.copy(
                    selectedUploadItems = merged,
                    isQueryingUploadItems = false,
                    repoName = suggestedRepo
                )
            }
            val totalSize = merged.sumOf { it.sizeBytes }
            coordinator.appendLog(
                LogLevel.INFO,
                "${queried.size} ta fayl qo'shildi (Jami: ${merged.size} ta, ${GitHubBuildCoordinator.formatBytes(totalSize)})."
            )
        }
    }

    fun onRemoveUploadItem(uri: Uri) {
        val target = uri.toString()
        _uiState.update { state ->
            state.copy(selectedUploadItems = state.selectedUploadItems.filterNot { it.uri.toString() == target })
        }
    }

    fun onClearUploadItems() {
        _uiState.update { it.copy(selectedUploadItems = emptyList()) }
        coordinator.appendLog(LogLevel.INFO, "Tanlangan fayllar ro'yxati tozalandi.")
    }

    fun onUnpackZipToggle(enabled: Boolean) {
        _uiState.update { it.copy(unpackZipInUploadMode = enabled) }
    }

    fun onStartBuild() {
        val state = _uiState.value
        val uri = state.selectedZipUri
        if (uri == null) {
            _toastMessage.value = "Avval loyiha ZIP faylini tanlang."
            coordinator.appendLog(LogLevel.WARN, "ZIP fayl tanlanmagan.")
            return
        }
        coordinator.startBuildPipeline(
            usernameInput = state.githubUsername,
            tokenInput = state.githubToken,
            repoNameInput = state.repoName,
            isPrivateRepo = state.isPrivateRepo,
            zipUri = uri,
            cachedSummary = state.zipSummary,
            targetOverride = state.targetOverride
        )
    }

    fun onStartUpload() {
        val state = _uiState.value
        if (state.selectedUploadItems.isEmpty()) {
            _toastMessage.value = "Yuklash uchun kamida bitta fayl yoki ZIP tanlang."
            coordinator.appendLog(LogLevel.WARN, "Yuklash uchun fayl tanlanmagan.")
            return
        }
        coordinator.startDirectUploadPipeline(
            usernameInput = state.githubUsername,
            tokenInput = state.githubToken,
            repoNameInput = state.repoName,
            isPrivateRepo = state.isPrivateRepo,
            selectedItems = state.selectedUploadItems,
            unpackZipFiles = state.unpackZipInUploadMode
        )
    }

    fun onCancelBuild() {
        coordinator.cancelBuild()
    }

    fun onClearLogs() {
        coordinator.clearLogs()
    }

    fun exportApkToUserUri(localFilePath: String, targetUri: Uri, apkId: Long?) {
        viewModelScope.launch {
            val ok = ApkStorageHelper.copyLocalFileToUri(app, localFilePath, targetUri)
            if (ok) {
                if (apkId != null) {
                    apkRepository.updateDownloadsUri(apkId, targetUri.toString())
                }
                _toastMessage.value = "Fayl telefoningizga muvaffaqiyatli yuklab olindi!"
                coordinator.appendLog(LogLevel.SUCCESS, "Fayl foydalanuvchi tanlagan papkaga saqlandi.")
            } else {
                _toastMessage.value = "Faylni saqlashda xatolik yuz berdi."
            }
        }
    }

    fun saveApkToPublicDownloads(apk: BuiltApkEntity) {
        viewModelScope.launch {
            val file = File(apk.localFilePath)
            if (!file.exists()) {
                _toastMessage.value = "Fayl topilmadi."
                return@launch
            }
            val savedUri = ApkStorageHelper.saveFileToPublicDownloads(app, apk.fileName, file)
            if (savedUri != null) {
                apkRepository.updateDownloadsUri(apk.id, savedUri)
                _toastMessage.value = "Download/APKForge/${apk.fileName} ga saqlandi!"
            } else {
                _toastMessage.value = "Fayl tayyor — 'Saqlash' oynasidan joy tanlang."
            }
        }
    }

    fun deleteBuiltApk(apk: BuiltApkEntity) {
        viewModelScope.launch {
            apkRepository.delete(apk)
            _toastMessage.value = "${apk.appName} ro'yxatdan o'chirildi."
        }
    }

    fun showMessage(message: String) {
        _toastMessage.value = message
    }

    fun consumeToast() {
        _toastMessage.value = null
    }
}
