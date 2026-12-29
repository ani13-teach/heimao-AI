package me.rerere.rikkahub.data.workspace

import org.junit.Assert.*
import org.junit.Test

class RoomSchema33Test {
    @Test fun currentGateRequiresTheModelColumnAndKeepsOldGateVersionSpecific() {
        val expected = ROOM_SCHEMA_33_EXPECTATION
        val current = expected.specification
        assertTrue(roomSchemaIsExact(current, expected))
        assertFalse(roomSchemaIsExact(roomSchema32ExpectedSnapshotForTest(), expected))
        assertFalse(roomSchema32IsExact(current))
        val missing = current.copy(tables = current.tables.map { table ->
            if (table.name == "ConversationEntity") table.copy(
                columns = table.columns.filterNot { it.name == "chat_model_id" },
            ) else table
        })
        assertFalse(roomSchemaIsExact(missing, expected))
        assertTrue(describeRoomSchemaDifference(missing, expected).contains("chat_model_id"))
        assertTrue(roomSchema32IsExact(roomSchema32ExpectedSnapshotForTest()))
    }
}
