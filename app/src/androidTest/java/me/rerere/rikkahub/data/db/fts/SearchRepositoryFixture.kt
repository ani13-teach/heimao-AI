package me.rerere.rikkahub.data.db.fts

import android.app.Application
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import io.requery.android.database.sqlite.SQLiteCustomExtension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import org.koin.core.context.GlobalContext

internal class SearchRepositoryFixture : AutoCloseable {
    val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val scope = AppScope()
    val settingsStore by lazy { GlobalContext.get().get<SettingsStore>() }
    private val databaseName = "search-fixture-${System.nanoTime()}.db"
    val database = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
        .openHelperFactory(RequerySQLiteOpenHelperFactory(listOf(
            RequerySQLiteOpenHelperFactory.ConfigurationOptions { options ->
                options.customExtensions.add(SQLiteCustomExtension(context.applicationInfo.nativeLibraryDir + "/libsimple", null))
                options
            },
        )))
        .addCallback(object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                ensureCurrentMessageFtsSchema(db)
            }
        })
        .build()
    val fts = MessageFtsManager(database)
    val repository = ConversationRepository(
        database.conversationDao(), database.messageNodeDao(), database.favoriteDao(), database,
        FilesManager(context, FilesRepository(database.managedFileDao()), scope), fts,
    )

    suspend fun indexSnapshot(): List<List<String>> = withContext(Dispatchers.IO) {
        database.openHelper.writableDatabase.query(
            "SELECT text, node_id, message_id, conversation_id, title, update_at FROM message_fts ORDER BY rowid",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add((0..5).map { cursor.getString(it) })
            }
        }
    }

    suspend fun sql(statement: String) = withContext(Dispatchers.IO) {
        database.openHelper.writableDatabase.execSQL(statement)
    }

    override fun close() {
        scope.cancel()
        database.close()
        context.deleteDatabase(databaseName)
    }
}
