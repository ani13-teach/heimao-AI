package me.rerere.rikkahub.ui.pages.backup

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.navigation3.runtime.NavKey
import androidx.test.platform.app.InstrumentationRegistry
import com.dokar.sonner.rememberToasterState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.sync.LocalBackupExport
import me.rerere.rikkahub.data.workspace.WorkspaceArchiveService
import me.rerere.rikkahub.service.BackupExportService
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.utils.UiState
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.UUID

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class BackupExportInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(effectContext = Dispatchers.Main)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val koin get() = GlobalContext.get()
    private val exporter get() = koin.get<LocalBackupExport>()
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    @Test
    fun localTabIsFirstAndSelectedOnEntry() {
        compose.setContent {
            val navigator = remember { Navigator(mutableStateListOf<NavKey>(Screen.Backup)) }
            CompositionLocalProvider(
                LocalNavController provides navigator,
                LocalToaster provides rememberToasterState(),
            ) {
                MaterialExpressiveTheme { BackupPage() }
            }
        }
        compose.onNodeWithText(context.getString(R.string.backup_page_import_export)).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.backup_page_local_backup_import)).assertIsDisplayed()
    }

    @Test
    fun exportContinuesAfterActivityStopsAndRemovesNotification() = runBlocking {
        requireStartedServices()
        withExport { destination, releaseArchive ->
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(exporter.state.value is UiState.Loading)
            assertForegroundNotification()
            val duplicate = File(context.cacheDir, "duplicate-${UUID.randomUUID()}.zip")
            exporter.start(Uri.fromFile(duplicate))
            releaseArchive()
            assertTrue(awaitResult() is UiState.Success)
            assertFalse(duplicate.exists())
            koin.get<WorkspaceArchiveService>().verifyBackupFile(destination)
            awaitNotificationRemoved()
            assertTrue(koin.get<SettingsStore>().settingsFlow.value.backupReminderConfig.lastBackupTime > 0)
        }
    }

    @Test
    fun writeFailureDoesNotRecordBackupTimeAndRemovesNotification() = runBlocking {
        requireStartedServices()
        withExport(invalidDestination = true) { _, releaseArchive ->
            val previous = koin.get<SettingsStore>().settingsFlow.value.backupReminderConfig.lastBackupTime
            releaseArchive()
            assertTrue(awaitResult() is UiState.Error)
            awaitNotificationRemoved()
            assertEquals(previous, koin.get<SettingsStore>().settingsFlow.value.backupReminderConfig.lastBackupTime)
        }
    }

    @Test
    fun serviceCancellationRemovesNotificationAndAllowsAnotherExport() = runBlocking {
        requireStartedServices()
        withExport { _, releaseArchive ->
            context.stopService(Intent(context, BackupExportService::class.java))
            assertTrue(awaitResult() is UiState.Error)
            awaitNotificationRemoved()
            exporter.consumeResult(exporter.state.value)
            assertEquals(UiState.Idle, exporter.state.value)
            releaseArchive()
        }
        withExport { destination, releaseArchive ->
            releaseArchive()
            assertTrue(awaitResult() is UiState.Success)
            awaitNotificationRemoved()
            assertTrue(destination.length() > 0)
        }
    }

    private suspend fun withExport(
        invalidDestination: Boolean = false,
        action: suspend (File, () -> Unit) -> Unit,
    ) = coroutineScope {
        check(context.packageName.endsWith(".debug"))
        val settings = koin.get<SettingsStore>()
        val reminder = settings.settingsFlow.value.backupReminderConfig
        val destination = File(context.cacheDir, "export-test-${UUID.randomUUID()}.zip")
        if (invalidDestination) check(destination.mkdir())
        val previousArchives = temporaryArchives()
        val locked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) {
            koin.get<WorkspaceRepository>().withWorkspaceCatalogArchiveLock {
                locked.complete(Unit)
                release.await()
            }
        }
        try {
            locked.await()
            exporter.consumeResult(exporter.state.value)
            compose.activityRule.scenario.onActivity { exporter.start(Uri.fromFile(destination)) }
            withTimeout(15_000) {
                while (notifications.activeNotifications.none { it.id == BackupExportService.NOTIFICATION_ID }) {
                    check(exporter.state.value !is UiState.Error) { exporter.state.value.toString() }
                    delay(20)
                }
            }
            assertForegroundNotification()
            action(destination) { release.complete(Unit) }
        } finally {
            context.stopService(Intent(context, BackupExportService::class.java))
            release.complete(Unit)
            holder.join()
            if (exporter.state.value is UiState.Loading) awaitResult()
            exporter.consumeResult(exporter.state.value)
            destination.delete()
            settings.update { it.copy(backupReminderConfig = reminder) }
        }
        assertEquals(previousArchives, temporaryArchives())
    }

    private fun requireStartedServices() {
        assumeFalse(
            "apksim instrument records service intents without running service lifecycle callbacks",
            System.getProperty("apksim.instrument") != null,
        )
    }

    private fun assertForegroundNotification() {
        val notification = notifications.activeNotifications.single {
            it.id == BackupExportService.NOTIFICATION_ID
        }.notification
        assertTrue(notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }

    private fun awaitResult(): UiState<Unit> {
        compose.waitUntil(timeoutMillis = 30_000) {
            exporter.state.value is UiState.Success || exporter.state.value is UiState.Error
        }
        return exporter.state.value
    }

    private fun awaitNotificationRemoved() {
        compose.waitUntil(timeoutMillis = 10_000) {
            notifications.activeNotifications.none { it.id == BackupExportService.NOTIFICATION_ID }
        }
    }

    private fun temporaryArchives() = context.cacheDir.listFiles().orEmpty()
        .filter { it.name.startsWith("backup_") || it.name.startsWith(".workspace-archive-") }
        .map { it.name }.toSet()
}
