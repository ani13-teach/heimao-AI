package me.rerere.rikkahub.data.workspace

internal const val ROOM_SCHEMA_33_VERSION = 33
internal const val ROOM_SCHEMA_33_IDENTITY_HASH = "b9ed8b430fff94847981a52c1fd1aff2"

internal val ROOM_SCHEMA_33_EXPECTATION: RoomSchemaExpectation by lazy {
    val previous = roomSchema32ExpectedSnapshotForTest()
    RoomSchemaExpectation(
        ROOM_SCHEMA_33_VERSION,
        ROOM_SCHEMA_33_IDENTITY_HASH,
        previous.copy(
            userVersion = ROOM_SCHEMA_33_VERSION,
            identityHash = ROOM_SCHEMA_33_IDENTITY_HASH,
            tables = previous.tables.map { table ->
                if (table.name == "ConversationEntity") table.copy(
                    columns = table.columns + RoomSchemaColumnSnapshot("chat_model_id", "TEXT", false, 0, null),
                ) else table
            },
        ),
    )
}
