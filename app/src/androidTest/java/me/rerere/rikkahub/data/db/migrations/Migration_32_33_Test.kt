package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration_32_33_Test {
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java,
        emptyList(), FrameworkSQLiteOpenHelperFactory(),
    )

    @Test fun migrationPreservesConversationsAndAddsIndependentNullableSelection() {
        val name = "migration-32-33-${System.nanoTime()}"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            helper.createDatabase(name, 32).use { db ->
                db.execSQL(
                    "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at, conversation_number) " +
                        "VALUES ('conversation-a', 'owner', 'preserved', '[]', 1, 2, 1), " +
                        "('conversation-c', 'owner', 'other', '[]', 1, 2, 2)",
                )
            }
            helper.runMigrationsAndValidate(name, 33, true, Migration_32_33).use { db ->
                db.query("SELECT title, chat_model_id FROM ConversationEntity WHERE id = 'conversation-a'").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("preserved", it.getString(0))
                    assertTrue(it.isNull(1))
                }
                db.execSQL("UPDATE ConversationEntity SET chat_model_id = 'model-a' WHERE id = 'conversation-a'")
                db.query("SELECT chat_model_id FROM ConversationEntity WHERE id = 'conversation-c'").use {
                    assertTrue(it.moveToFirst())
                    assertTrue(it.isNull(0))
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
