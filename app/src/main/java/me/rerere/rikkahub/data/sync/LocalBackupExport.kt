package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.workspace.WorkspaceArchiveService
import me.rerere.rikkahub.service.BackupExportService
import me.rerere.rikkahub.utils.UiState
import java.io.File

class LocalBackupExport(
    private val context: Context,
    private val archiveService: WorkspaceArchiveService,
    private val settingsStore: SettingsStore,
) {
    private val mutableState = MutableStateFlow<UiState<Unit>>(UiState.Idle)
    val state = mutableState.asStateFlow()

    fun start(target: Uri) {
        if (!mutableState.compareAndSet(UiState.Idle, UiState.Loading)) return
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, BackupExportService::class.java).setData(target),
            )
        } catch (error: Exception) {
            fail(error)
        }
    }

    fun consumeResult(result: UiState<Unit>) {
        if (result is UiState.Success || result is UiState.Error) {
            mutableState.compareAndSet(result, UiState.Idle)
        }
    }

    internal fun fail(error: Throwable) {
        mutableState.value = UiState.Error(error)
    }

    internal suspend fun export(target: Uri) {
        try {
            writeBackup(target)
            settingsStore.update { settings ->
                settings.copy(
                    backupReminderConfig = settings.backupReminderConfig.copy(
                        lastBackupTime = System.currentTimeMillis(),
                    ),
                )
            }
            mutableState.value = UiState.Success(Unit)
        } catch (error: Throwable) {
            fail(error)
            if (error is kotlinx.coroutines.CancellationException) throw error
        }
    }

    private suspend fun writeBackup(target: Uri) {
        var archive: File? = null
        try {
            val generated = archiveService.createBackupFile(includeDatabase = true, includeFiles = true)
            archive = generated
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(target, "wt")?.use { output ->
                    generated.inputStream().use { input -> copyBackupStream(input, output) }
                } ?: error("Unable to open selected export destination")
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                archive?.let { file ->
                    check(!file.exists() || file.delete()) { "Unable to clean temporary backup: ${file.path}" }
                }
            }
        }
    }
}
