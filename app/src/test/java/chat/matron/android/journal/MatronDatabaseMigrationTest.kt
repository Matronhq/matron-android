package chat.matron.android.journal

import chat.matron.android.models.ItemWorking
import chat.matron.android.models.ItemHandover
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import chat.matron.android.journal.db.ItemOutboxEntity
import chat.matron.android.journal.db.MatronDatabase
import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemKind
import chat.matron.android.models.Milestone
import chat.matron.android.models.MilestoneKind
import chat.matron.android.models.Mission
import chat.matron.android.models.MissionConversation
import chat.matron.android.models.TrackerComment
import chat.matron.android.models.TrackerItem
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/// Exercises the hand-written migrations against hand-built old-version
/// database files. The app
/// ships with no destructive-migration fallback (deliberately — silently
/// wiping the mirror on a schema mismatch would eat local state), so a wrong
/// hand-written migration means every existing install crashes on upgrade.
/// Room validates the post-migration schema against the entities at open;
/// this test fails if the CREATE TABLE here and OutboxEntity ever drift.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class MatronDatabaseMigrationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /// Builds the exact v1 schema Room generated for version 1 (conversation
    /// + event + meta, no outbox), stamped user_version = 1.
    private fun buildV1(file: File) {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE `conversation` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`session_state` TEXT NOT NULL, `last_seq` INTEGER NOT NULL, `snippet` TEXT NOT NULL, " +
                    "`created_at` INTEGER NOT NULL, `last_activity_ts` INTEGER, `muted` INTEGER NOT NULL, " +
                    "`hidden` INTEGER NOT NULL, `read_up_to_seq` INTEGER NOT NULL, `unread_count` INTEGER NOT NULL, " +
                    "`parent_convo_id` TEXT, PRIMARY KEY(`id`))"
            )
            db.execSQL("CREATE INDEX `index_conversation_parent_convo_id` ON `conversation` (`parent_convo_id`)")
            db.execSQL(
                "CREATE TABLE `event` (`seq` INTEGER NOT NULL, `convo_id` TEXT NOT NULL, `ts` INTEGER NOT NULL, " +
                    "`sender` TEXT NOT NULL, `type` TEXT NOT NULL, `payload` TEXT NOT NULL, PRIMARY KEY(`seq`))"
            )
            db.execSQL("CREATE INDEX `index_event_convo_id` ON `event` (`convo_id`)")
            db.execSQL("CREATE TABLE `meta` (`key` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`key`))")
            db.execSQL(
                "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)"
            )
            db.execSQL("INSERT INTO meta VALUES ('cursor', '7')")
            db.version = 1
        }
    }

    /// v1 plus the exact v2 outbox schema (MIGRATION_1_2's own SQL is the
    /// Room-generated shape, so reusing it here builds a faithful v2 file),
    /// stamped user_version = 2.
    private fun buildV2(file: File) {
        buildV1(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE `outbox` (`local_id` TEXT NOT NULL, `convo_id` TEXT NOT NULL, " +
                    "`body` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `state` TEXT NOT NULL, " +
                    "`attempts` INTEGER NOT NULL, `last_error` TEXT, PRIMARY KEY(`local_id`))"
            )
            db.execSQL("CREATE INDEX `index_outbox_convo_id` ON `outbox` (`convo_id`)")
            db.version = 2
        }
    }

    /// v2 plus the exact v3 summary_entry schema (MIGRATION_2_3's SQL is the
    /// Room-generated shape), with one pre-existing conversation row, stamped
    /// user_version = 3.
    private fun buildV3(file: File) {
        buildV2(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE `summary_entry` (`convo_id` TEXT NOT NULL, `seq` INTEGER NOT NULL, " +
                    "`toc` TEXT NOT NULL, `detail` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`convo_id`, `seq`))"
            )
            db.execSQL("CREATE INDEX `index_summary_entry_convo_id` ON `summary_entry` (`convo_id`)")
            db.execSQL(
                "INSERT INTO conversation VALUES ('c1', 'Fix the parser', 'running', 3, 's', 1, NULL, 0, 0, 0, 0, NULL)"
            )
            db.version = 3
        }
    }

    @Test
    fun migratesV1FileToCurrentAndOutboxWorks() = runBlocking {
        val file = File.createTempFile("migration-test", ".sqlite").also { it.delete() }
        buildV1(file)

        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            // Pre-migration data survives…
            assertEquals(7L, store.cursor())
            // …and the migrated outbox table is fully usable.
            store.outboxInsert("a", "c1", "hello")
            assertEquals(listOf("a"), store.outboxPending().map { it.localID })
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_2_3 (summaries TOC, apple #124 port): a v2 install upgrades
    /// in place, keeps its data, and the new `summary_entry` table is fully
    /// usable — a `summary` frame applied post-upgrade lands a TOC row.
    @Test
    fun migratesV2FileToV3AndSummaryEntriesWork() = runBlocking {
        val file = File.createTempFile("migration-test", ".sqlite").also { it.delete() }
        buildV2(file)

        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            // Pre-migration data survives…
            assertEquals(7L, store.cursor())
            // …and the migrated summary_entry table is fully usable.
            store.applyJournal(
                JournalEvent(
                    seq = 8, convoID = "c1", ts = Instant.ofEpochMilli(8_000),
                    sender = "agent:a", type = "summary",
                    payload = buildJsonObject { put("toc", "Did the thing") },
                )
            )
            assertEquals(listOf(8L), store.summaryEntries("c1").map { it.seq })
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_2_3's backfill (bugbot "Migration skips existing summaries"):
    /// `summary` events already in the mirror sit at/below the sync cursor, so
    /// no ingest path ever re-processes them — the migration itself must
    /// project them into `summary_entry`, applying the live path's accept/skip
    /// contract (only `summary` frames with a non-empty `toc`).
    @Test
    fun migrationBackfillsSummaryEntriesFromStoredEvents() = runBlocking {
        val file = File.createTempFile("migration-test", ".sqlite").also { it.delete() }
        buildV2(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            // Valid summary → backfilled.
            db.execSQL(
                "INSERT INTO event VALUES (3, 'c1', 3000, 'agent:a', 'summary', " +
                    "'{\"toc\": \"Fixed the build\", \"detail\": \"Pinned the toolchain\"}')"
            )
            // Empty toc → skipped, exactly like the live ingest path.
            db.execSQL("INSERT INTO event VALUES (4, 'c1', 4000, 'agent:a', 'summary', '{\"toc\": \"\"}')")
            // Non-summary → skipped.
            db.execSQL("INSERT INTO event VALUES (5, 'c1', 5000, 'user:alice', 'text', '{\"body\": \"hi\"}')")
        }

        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val entries = store.summaryEntries("c1")
            assertEquals(listOf(3L), entries.map { it.seq })
            assertEquals("Fixed the build", entries.single().toc)
            assertEquals("Pinned the toolchain", entries.single().detail)
            assertEquals(3000L, entries.single().createdAt)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_3_4 (agent-box attribution, port of matron-apple's GRDB v5):
    /// a hand-built v3 file gains `conversation.agent_device_id` and the
    /// `agent` table, existing rows keep NULL (no chip until the next
    /// snapshot), and both new surfaces are fully usable after open.
    @Test
    fun migratesV3FileToV4AndAgentRosterWorks() = runBlocking {
        val file = File.createTempFile("migration-test-v3", ".sqlite").also { it.delete() }
        buildV3(file)

        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            // The pre-migration row survives with a NULL box (no chip).
            assertEquals(null, store.conversation("c1")?.agentDeviceID)
            // The new column is writable…
            store.refreshSummaries(
                listOf(ConvoSummaryDTO("c1", "Fix the parser", "running", 4, "s", 1, agentDeviceID = 7)),
            )
            assertEquals(7L, store.conversation("c1")?.agentDeviceID)
            // …and the migrated agent table is fully usable.
            store.replaceAgents(listOf(AgentDTO(7, "dev-y")))
            assertEquals(mapOf(7L to "dev-y"), store.agentNames())
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_4_5 (multi-agent room membership, port of matron-apple's
    /// GRDB v6): a hand-built v4 file gains `conversation.participants`,
    /// existing rows keep NULL (no room tags until the next snapshot /
    /// membership convo_meta), and the new column is fully usable after open.
    @Test
    fun migratesV4FileToV5AndParticipantsWork() = runBlocking {
        val file = File.createTempFile("migration-test-v4", ".sqlite").also { it.delete() }
        // The exact v4 schema Room generated (v3 tables + agent table +
        // agent_device_id, no participants column), stamped user_version = 4.
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE `conversation` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`session_state` TEXT NOT NULL, `last_seq` INTEGER NOT NULL, `snippet` TEXT NOT NULL, " +
                    "`created_at` INTEGER NOT NULL, `last_activity_ts` INTEGER, `muted` INTEGER NOT NULL, " +
                    "`hidden` INTEGER NOT NULL, `read_up_to_seq` INTEGER NOT NULL, `unread_count` INTEGER NOT NULL, " +
                    "`parent_convo_id` TEXT, `agent_device_id` INTEGER, PRIMARY KEY(`id`))"
            )
            db.execSQL("CREATE INDEX `index_conversation_parent_convo_id` ON `conversation` (`parent_convo_id`)")
            db.execSQL(
                "CREATE TABLE `event` (`seq` INTEGER NOT NULL, `convo_id` TEXT NOT NULL, `ts` INTEGER NOT NULL, " +
                    "`sender` TEXT NOT NULL, `type` TEXT NOT NULL, `payload` TEXT NOT NULL, PRIMARY KEY(`seq`))"
            )
            db.execSQL("CREATE INDEX `index_event_convo_id` ON `event` (`convo_id`)")
            db.execSQL("CREATE TABLE `meta` (`key` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`key`))")
            db.execSQL(
                "CREATE TABLE `outbox` (`local_id` TEXT NOT NULL, `convo_id` TEXT NOT NULL, " +
                    "`body` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `state` TEXT NOT NULL, " +
                    "`attempts` INTEGER NOT NULL, `last_error` TEXT, PRIMARY KEY(`local_id`))"
            )
            db.execSQL("CREATE INDEX `index_outbox_convo_id` ON `outbox` (`convo_id`)")
            db.execSQL(
                "CREATE TABLE `summary_entry` (`convo_id` TEXT NOT NULL, `seq` INTEGER NOT NULL, " +
                    "`toc` TEXT NOT NULL, `detail` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`convo_id`, `seq`))"
            )
            db.execSQL("CREATE INDEX `index_summary_entry_convo_id` ON `summary_entry` (`convo_id`)")
            db.execSQL("CREATE TABLE `agent` (`id` INTEGER NOT NULL, `name` TEXT NOT NULL, PRIMARY KEY(`id`))")
            db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            db.execSQL(
                "INSERT INTO conversation VALUES ('room', 'mac ↔ dev-z', 'waiting', 3, 's', 1, NULL, 0, 0, 0, 0, NULL, 7)"
            )
            db.version = 4
        }

        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            // The pre-migration row survives with no membership (no room tags).
            assertEquals(emptyList<Long>(), store.conversation("room")?.participantIDs)
            // The new column is writable and round-trips.
            store.refreshSummaries(
                listOf(
                    ConvoSummaryDTO(
                        "room", "mac ↔ dev-z", "waiting", 4, "s", 1,
                        agentDeviceID = 7, participants = listOf(7, 9),
                    ),
                ),
            )
            assertEquals(listOf(7L, 9L), store.conversation("room")?.participantIDs)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// The exact v5 schema (v4 + `conversation.participants`), stamped
    /// user_version = 5, with one agent row carrying no tag.
    private fun buildV5(file: File) {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE `conversation` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`session_state` TEXT NOT NULL, `last_seq` INTEGER NOT NULL, `snippet` TEXT NOT NULL, " +
                    "`created_at` INTEGER NOT NULL, `last_activity_ts` INTEGER, `muted` INTEGER NOT NULL, " +
                    "`hidden` INTEGER NOT NULL, `read_up_to_seq` INTEGER NOT NULL, `unread_count` INTEGER NOT NULL, " +
                    "`parent_convo_id` TEXT, `agent_device_id` INTEGER, PRIMARY KEY(`id`))"
            )
            db.execSQL("CREATE INDEX `index_conversation_parent_convo_id` ON `conversation` (`parent_convo_id`)")
            db.execSQL(
                "CREATE TABLE `event` (`seq` INTEGER NOT NULL, `convo_id` TEXT NOT NULL, `ts` INTEGER NOT NULL, " +
                    "`sender` TEXT NOT NULL, `type` TEXT NOT NULL, `payload` TEXT NOT NULL, PRIMARY KEY(`seq`))"
            )
            db.execSQL("CREATE INDEX `index_event_convo_id` ON `event` (`convo_id`)")
            db.execSQL("CREATE TABLE `meta` (`key` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`key`))")
            db.execSQL(
                "CREATE TABLE `outbox` (`local_id` TEXT NOT NULL, `convo_id` TEXT NOT NULL, " +
                    "`body` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `state` TEXT NOT NULL, " +
                    "`attempts` INTEGER NOT NULL, `last_error` TEXT, PRIMARY KEY(`local_id`))"
            )
            db.execSQL("CREATE INDEX `index_outbox_convo_id` ON `outbox` (`convo_id`)")
            db.execSQL(
                "CREATE TABLE `summary_entry` (`convo_id` TEXT NOT NULL, `seq` INTEGER NOT NULL, " +
                    "`toc` TEXT NOT NULL, `detail` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`convo_id`, `seq`))"
            )
            db.execSQL("CREATE INDEX `index_summary_entry_convo_id` ON `summary_entry` (`convo_id`)")
            db.execSQL("CREATE TABLE `agent` (`id` INTEGER NOT NULL, `name` TEXT NOT NULL, PRIMARY KEY(`id`))")
            db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            db.execSQL(
                "INSERT INTO conversation VALUES ('room', 'mac ↔ dev-z', 'waiting', 3, 's', 1, NULL, 0, 0, 0, 0, NULL, 7)"
            )
            db.execSQL("ALTER TABLE `conversation` ADD COLUMN `participants` TEXT")
            db.version = 5
        }
    }

    /// MIGRATION_5_6 (journal-held tag characters, apple #158): a v5 file
    /// gains `agent.tag_char`, existing rows read as automatic (NULL), and
    /// the column is fully usable after open.
    @Test
    fun migratesV5FileToV6AndTagCharsWork() = runBlocking {
        val file = File.createTempFile("migration-test-v5", ".sqlite").also { it.delete() }
        buildV5(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("INSERT INTO agent VALUES (7, 'dev-y')")
        }
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            assertEquals(mapOf(7L to "dev-y"), store.agentNames())
            assertEquals(emptyMap<Long, String>(), store.agentTags())
            store.applyDeviceMeta(7, "dev-y", tagChar = "Q", tagCharKnown = true)
            assertEquals(mapOf(7L to "Q"), store.agentTags())
        } finally {
            database.close()
            file.delete()
        }
    }

    /// The exact v6 schema (v5 + `agent.tag_char`), stamped user_version = 6.
    private fun buildV6(file: File) {
        buildV5(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("ALTER TABLE `agent` ADD COLUMN `tag_char` TEXT")
            db.version = 6
        }
    }

    /// MIGRATION_6_7 (the task & decision tracker cache, port of
    /// matron-apple's GRDB v9): a v6 file gains `item`, `item_comment` and
    /// `item_outbox`, pre-existing rows survive, and all three tables are
    /// fully usable after open — Room validates the hand-written CREATEs
    /// against the entities here, so a drift fails this test rather than
    /// every upgrading install.
    @Test
    fun migratesV6FileToV7AndTrackerTablesWork() = runBlocking {
        val file = File.createTempFile("migration-test-v6", ".sqlite").also { it.delete() }
        buildV6(file)
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            assertEquals("pre-migration rows survive", "mac ↔ dev-z", store.conversation("room")?.title)
            store.upsertItems(
                listOf(TrackerItem(id = "it_1", num = 1, kind = ItemKind.TASK, title = "T", originConvoID = "room")),
            )
            assertEquals("T", store.item("it_1")?.title)
            store.replaceComments("it_1", listOf(TrackerComment("ic_1", "it_1", ItemAuthor.USER, body = "x")))
            assertEquals(listOf("ic_1"), store.comments("it_1").map { it.id })
            store.itemOutboxInsert(ItemOutboxEntity("L1", "it_1", ItemOutboxEntity.OP_COMMENT, "{}", 0, 0, null))
            assertEquals(listOf("L1"), store.itemOutboxPending().map { it.localID })
        } finally {
            database.close()
            file.delete()
        }
    }

    /// The exact v7 schema (v6 + the tracker tables — MIGRATION_6_7's own
    /// SQL), stamped user_version = 7, with one item row already cached.
    private fun buildV7(file: File) {
        buildV6(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `item` (" +
                    "`id` TEXT NOT NULL, `num` INTEGER NOT NULL, `kind` TEXT NOT NULL, `state` TEXT NOT NULL, " +
                    "`resolution` TEXT, `awaiting` TEXT, `rank` REAL NOT NULL, `title` TEXT NOT NULL, " +
                    "`body` TEXT NOT NULL, `labels_json` TEXT NOT NULL, `links_json` TEXT NOT NULL, " +
                    "`attachments_json` TEXT NOT NULL, `supersedes` TEXT, `origin_convo_id` TEXT NOT NULL, " +
                    "`created_by` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, " +
                    "`closed_at` INTEGER, `comment_count` INTEGER NOT NULL, `last_comment_at` INTEGER, " +
                    "`has_image` INTEGER NOT NULL, `mission_id` TEXT, `mission_num` INTEGER, " +
                    "PRIMARY KEY(`id`))"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_item_origin_convo_id` ON `item` (`origin_convo_id`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `item_comment` (" +
                    "`id` TEXT NOT NULL, `item_id` TEXT NOT NULL, `author` TEXT NOT NULL, " +
                    "`device_id` INTEGER NOT NULL, `kind` TEXT NOT NULL, `body` TEXT NOT NULL, " +
                    "`attachments_json` TEXT NOT NULL, `meta_json` TEXT, `created_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`id`))"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_item_comment_item_id` ON `item_comment` (`item_id`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `item_outbox` (" +
                    "`local_id` TEXT NOT NULL, `item_id` TEXT, `op` TEXT NOT NULL, `payload_json` TEXT NOT NULL, " +
                    "`created_at` INTEGER NOT NULL, `attempts` INTEGER NOT NULL, `last_error` TEXT, " +
                    "PRIMARY KEY(`local_id`))"
            )
            db.execSQL(
                "INSERT INTO `item` (`id`, `num`, `kind`, `state`, `rank`, `title`, `body`, `labels_json`, `links_json`, " +
                    "`attachments_json`, `origin_convo_id`, `created_by`, `created_at`, `updated_at`, `comment_count`, `has_image`) " +
                    "VALUES ('it_1', 5, 'task', 'open', 1024, 'Existing', '', '[]', '[]', '[]', 'room', 'agent', 1, 2, 0, 0)"
            )
            db.version = 7
        }
    }

    /// MIGRATION_7_8 (the mission cache, port of matron-apple's GRDB v10):
    /// a v7 file gains `mission`, `milestone` and `mission_conversation`
    /// plus the `item(mission_id, state, awaiting)` index; pre-existing
    /// rows survive, and every mission read works after open — Room
    /// validates the hand-written CREATEs (index names included) against
    /// the entities here, so a drift fails this test rather than every
    /// upgrading install.
    @Test
    fun migratesV7FileToV8AndMissionTablesWork() = runBlocking {
        val file = File.createTempFile("migration-test-v7", ".sqlite").also { it.delete() }
        buildV7(file)
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            assertEquals("pre-migration rows survive", "mac ↔ dev-z", store.conversation("room")?.title)
            assertEquals("Existing", store.item("it_1")?.title)
            store.upsertMissions(listOf(Mission(id = "ms_1", num = 61, title = "M", originConvoID = "room")))
            assertEquals("M", store.mission("ms_1")?.title)
            store.replaceMilestones(
                "ms_1",
                listOf(Milestone(id = "ml_1", missionID = "ms_1", num = 62, kind = MilestoneKind.PROGRESS, title = "T", convoID = "room", seq = 9)),
            )
            assertEquals(listOf(9L), store.milestones("ms_1").map { it.seq })
            store.replaceMissionConversations("ms_1", listOf(MissionConversation("room", "S", null, "running")))
            assertEquals(listOf("room"), store.missionConversations("ms_1").map { it.id })
            assertEquals("ms_1", store.missionID("room"))
            assertEquals("the item index is in place: the mission page's query runs", emptyList<String>(), store.missionItems("ms_1").map { it.id })
        } finally {
            database.close()
            file.delete()
        }
    }

    /// The exact v8 schema (v7 + the mission tables — MIGRATION_7_8's own
    /// SQL), stamped user_version = 8.
    private fun buildV8(file: File) {
        buildV7(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `mission` (" +
                    "`id` TEXT NOT NULL, `num` INTEGER NOT NULL, `state` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`body` TEXT NOT NULL, `close_summary` TEXT, `closed_by` TEXT, " +
                    "`closed_over_open_items` INTEGER NOT NULL, `origin_convo_id` TEXT NOT NULL, " +
                    "`origin_device_id` INTEGER NOT NULL, `created_by` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
                    "`updated_at` INTEGER NOT NULL, `last_milestone_at` INTEGER, `closed_at` INTEGER, " +
                    "`open_items` INTEGER NOT NULL, `needs_you` INTEGER NOT NULL, `conversation_count` INTEGER NOT NULL, " +
                    "`milestone_count` INTEGER NOT NULL, `last_milestone_json` TEXT, " +
                    "PRIMARY KEY(`id`))"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_mission_state_last_milestone_at` ON `mission` (`state`, `last_milestone_at`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_mission_origin_convo_id` ON `mission` (`origin_convo_id`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `milestone` (" +
                    "`id` TEXT NOT NULL, `mission_id` TEXT NOT NULL, `num` INTEGER NOT NULL, `kind` TEXT NOT NULL, " +
                    "`title` TEXT NOT NULL, `body` TEXT NOT NULL, `convo_id` TEXT NOT NULL, `seq` INTEGER NOT NULL, " +
                    "`device_id` INTEGER NOT NULL, `created_by` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`id`))"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_milestone_mission_id_created_at` ON `milestone` (`mission_id`, `created_at`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_milestone_convo_id_seq` ON `milestone` (`convo_id`, `seq`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `mission_conversation` (" +
                    "`mission_id` TEXT NOT NULL, `convo_id` TEXT NOT NULL, `title` TEXT NOT NULL, `box` TEXT, " +
                    "`state` TEXT NOT NULL, PRIMARY KEY(`mission_id`, `convo_id`))"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_item_mission_id_state_awaiting` ON `item` (`mission_id`, `state`, `awaiting`)")
            db.version = 8
        }
    }

    private fun indexNames(database: MatronDatabase, table: String): List<String> =
        database.openHelper.readableDatabase.query("PRAGMA index_list('$table')").use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow("name")
            buildList { while (cursor.moveToNext()) add(cursor.getString(nameColumn)) }
        }

    private fun indexColumns(database: MatronDatabase, index: String): List<String> =
        database.openHelper.readableDatabase.query("PRAGMA index_info('$index')").use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow("name")
            buildList { while (cursor.moveToNext()) add(cursor.getString(nameColumn)) }
        }

    /// MIGRATION_8_9 (launch performance, port of matron-apple's GRDB v11 /
    /// #212): the `event(type, ts)` index the sweeps range-scan exists with
    /// its columns in the order the range scan needs.
    @Test
    fun migratesV8FileToV9AndCreatesTheTypeTsIndex() = runBlocking {
        val file = File.createTempFile("migration-test-v8", ".sqlite").also { it.delete() }
        buildV8(file)
        val database = MatronDatabase.open(context, file)
        try {
            val names = indexNames(database, "event")
            assertTrue("the sweep's covering index is missing: $names", "event_type_ts" in names)
            assertEquals(
                "column order decides whether the range scan works",
                listOf("type", "ts"), indexColumns(database, "event_type_ts"),
            )
        } finally {
            database.close()
            file.delete()
        }
    }

    /// The v9 backfill: `last_message_type` / `expired_snippet` are derived
    /// from the NEWEST message-type event of each conversation already in
    /// the mirror — a bookkeeping frame after it must not win, a text
    /// newest gets no command stub, and a conversation with no message-type
    /// event at all stays NULL/NULL.
    @Test
    fun migrationBackfillsLastMessageTypeAndExpiredSnippetFromStoredEvents() = runBlocking {
        val file = File.createTempFile("migration-test-v8", ".sqlite").also { it.delete() }
        buildV8(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for (id in listOf("c1", "c2", "c3", "c4", "c5")) {
                db.execSQL(
                    "INSERT INTO conversation VALUES ('$id', 'T-$id', 'running', 0, '', 0, NULL, 0, 0, 0, 0, NULL, NULL, NULL)"
                )
            }
            // c1: newest message-type row is a live-log tool_output; the
            // read_marker after it is not a message.
            db.execSQL("INSERT INTO event VALUES (1, 'c1', 1000, 'agent:a', 'text', '{\"body\": \"hi\"}')")
            db.execSQL(
                "INSERT INTO event VALUES (2, 'c1', 2000, 'agent:a', 'tool_output', " +
                    "'{\"command\": \"make test\", \"live_log\": true, \"snippet\": \"out\"}')"
            )
            db.execSQL("INSERT INTO event VALUES (3, 'c1', 3000, 'user:alice', 'read_marker', '{\"up_to_seq\": 2}')")
            // c2: newest message-type row is plain text.
            db.execSQL(
                "INSERT INTO event VALUES (4, 'c2', 4000, 'agent:a', 'tool_output', " +
                    "'{\"command\": \"ls\", \"live_log\": true}')"
            )
            db.execSQL("INSERT INTO event VALUES (5, 'c2', 5000, 'agent:a', 'text', '{\"body\": \"after\"}')")
            // c3: no message-type event at all.
            db.execSQL("INSERT INTO event VALUES (6, 'c3', 6000, 'agent:a', 'session_status', '{\"state\": \"idle\"}')")
            // c4: a legacy tool_output (no live_log, not expired) keeps its
            // durable snippet — no stub, or the read path would hide it.
            db.execSQL(
                "INSERT INTO event VALUES (7, 'c4', 7000, 'agent:a', 'tool_output', " +
                    "'{\"command\": \"legacy\", \"snippet\": \"kept\"}')"
            )
            // c5: a server-tombstoned row — the list has only the command to show.
            db.execSQL(
                "INSERT INTO event VALUES (8, 'c5', 8000, 'agent:a', 'tool_output', " +
                    "'{\"command\": \"make build\", \"expired\": true}')"
            )
        }

        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            assertEquals("tool_output", store.conversation("c1")?.lastMessageType)
            assertEquals("$ make test", store.conversation("c1")?.expiredSnippet)
            assertEquals("text", store.conversation("c2")?.lastMessageType)
            assertNull("only tool_output gets a command stub", store.conversation("c2")?.expiredSnippet)
            assertNull("no message-type event means no last message type", store.conversation("c3")?.lastMessageType)
            assertNull(store.conversation("c3")?.expiredSnippet)
            assertEquals("tool_output", store.conversation("c4")?.lastMessageType)
            assertNull("a legacy payload keeps its real snippet", store.conversation("c4")?.expiredSnippet)
            assertEquals("$ make build", store.conversation("c5")?.expiredSnippet)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_9_10: `mission_conversation` gains `auto_title`. A row
    /// cached before the upgrade survives with no topic, and a new one
    /// keeps its topic — Room validates the column against the entity at
    /// open, so a drift fails here.
    @Test
    fun migratesToV10AndMissionConversationsKeepTheirAutoTitle() = runBlocking {
        val file = File.createTempFile("migration-test-v8", ".sqlite").also { it.delete() }
        buildV8(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("INSERT INTO mission_conversation VALUES ('ms_1', 'old', '[ab] Launch', 'box-2', 'running')")
        }
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val old = store.missionConversations("ms_1").single()
            assertEquals("[ab] Launch", old.title)
            assertNull(old.autoTitle)
            store.replaceMissionConversations(
                "ms_1",
                listOf(MissionConversation("new", "[ab] Launch", "box-2", "running", autoTitle = "[ab] Fix the login page")),
            )
            assertEquals("[ab] Fix the login page", store.missionConversations("ms_1").single().autoTitle)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_10_11: `item` gains `actions_json` and `chosen_action`. An
    /// item cached before the upgrade reads as offering no buttons, and a
    /// notice written after it keeps its Seen button and tap.
    @Test
    fun migratesToV11AndItemsKeepTheirOwnButtons() = runBlocking {
        val file = File.createTempFile("migration-test-v7", ".sqlite").also { it.delete() }
        buildV7(file)
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val cached = store.items(chat.matron.android.models.ItemsScope.All)
            assertTrue("the v7 fixture caches an item", cached.isNotEmpty())
            assertTrue(cached.all { it.actions.isEmpty() && it.chosenAction == null })
            val notice = TrackerItem(
                id = "it_n", num = 99, kind = ItemKind.NOTICE, title = "Deploy finished", originConvoID = "c1",
                actions = listOf("Seen"), chosenAction = "Seen",
            )
            store.upsertItems(listOf(notice))
            val stored = store.items(chat.matron.android.models.ItemsScope.All).single { it.id == "it_n" }
            assertEquals(ItemKind.NOTICE, stored.kind)
            assertEquals(listOf("Seen"), stored.actions)
            assertEquals("Seen", stored.chosenAction)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_11_12: `item` gains `origin_convo_title` and `mission`
    /// gains `name`. Rows cached before the upgrade read as untitled /
    /// unnamed, and rows written after it keep both — Room validates the new
    /// columns against the entities at open, so a drift fails here.
    @Test
    fun migratesToV12AndKeepsOriginTitlesAndMissionNames() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v12", ".sqlite").also { it.delete() }
        buildV8(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "INSERT INTO mission VALUES ('ms_old', 60, 'open', 'Old mission', '', NULL, NULL, 0, 'c1', 0, " +
                    "'agent', 1000, 1000, NULL, NULL, 0, 0, 0, 0, NULL)"
            )
        }
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val cached = store.items(chat.matron.android.models.ItemsScope.All)
            assertTrue("the v7 fixture caches an item", cached.isNotEmpty())
            assertTrue(cached.all { it.originConvoTitle == null })
            val old = store.mission("ms_old")
            assertNotNull(old)
            assertNull(old!!.name)
            assertEquals("Old mission", old.displayName)

            store.upsertItems(
                listOf(TrackerItem(id = "it_t", num = 98, kind = ItemKind.TASK, title = "Ship", originConvoID = "c9", originConvoTitle = "Release")),
            )
            assertEquals("Release", store.items(chat.matron.android.models.ItemsScope.All).single { it.id == "it_t" }.originConvoTitle)
            store.upsertMissions(listOf(Mission(id = "ms_new", num = 61, title = "Missions & milestones", name = "Missions", originConvoID = "c1")))
            assertEquals("Missions", store.mission("ms_new")?.name)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_12_13: `item` gains `working_json`. Rows cached before the
    /// upgrade read as "nothing to show", and rows written after it keep the
    /// state, and lose it again when the next copy has none.
    @Test
    fun migratesToV13AndKeepsAnItemsWorkingState() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v13", ".sqlite").also { it.delete() }
        buildV8(file)
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val cached = store.items(chat.matron.android.models.ItemsScope.All)
            assertTrue("the v7 fixture caches an item", cached.isNotEmpty())
            assertTrue(cached.all { it.working == null })

            val working = ItemWorking(
                ItemWorking.State.QUEUED, since = Instant.ofEpochMilli(5_000), until = Instant.ofEpochMilli(605_000),
            )
            val item = TrackerItem(id = "it_w", num = 99, kind = ItemKind.QUESTION, title = "Ship?", originConvoID = "c9", working = working)
            store.upsertItems(listOf(item))
            assertEquals(working, store.item("it_w")?.working)
            store.upsertItems(listOf(item.copy(working = null)))
            assertNull(store.item("it_w")?.working)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_13_14: `item_outbox` gains `rejected_reason`. A reply queued
    /// before the upgrade is not refused and still drains; a refused one
    /// keeps its reason and leaves the drain until it is retried.
    @Test
    fun migratesToV14AndQueuedRepliesStillDrain() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v14", ".sqlite").also { it.delete() }
        buildV8(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "INSERT INTO item_outbox VALUES ('L_old', 'it_1', 'comment', '{\"body\":\"queued\"}', 1, 0, NULL)"
            )
        }
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val old = store.itemOutboxRows("it_1").single()
            assertNull(old.rejectedReason)
            assertEquals(listOf("L_old"), store.itemOutboxPending().map { it.localID })

            store.itemOutboxMarkRejected("L_old", "The server refused it (HTTP 400).")
            assertEquals("The server refused it (HTTP 400).", store.itemOutboxRows("it_1").single().rejectedReason)
            assertTrue(store.itemOutboxPending().isEmpty())
            store.itemOutboxClearRejection("L_old")
            assertEquals(listOf("L_old"), store.itemOutboxPending().map { it.localID })
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_14_15: `item` gains `last_user_input_at`. A row cached before
    /// the upgrade has none, so it sorts by its close time; a row written
    /// after it keeps the time, and loses it again when the next copy has
    /// none.
    @Test
    fun migratesToV15AndKeepsAnItemsLastUserInput() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v15", ".sqlite").also { it.delete() }
        buildV8(file)
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val cached = store.items(chat.matron.android.models.ItemsScope.All)
            assertTrue("the v7 fixture caches an item", cached.isNotEmpty())
            assertTrue(cached.all { it.lastUserInputAt == null })

            val item = TrackerItem(
                id = "it_u", num = 99, kind = ItemKind.QUESTION, title = "Ship?", originConvoID = "c9",
                lastUserInputAt = Instant.ofEpochMilli(7_000),
            )
            store.upsertItems(listOf(item))
            assertEquals(Instant.ofEpochMilli(7_000), store.item("it_u")?.lastUserInputAt)
            store.upsertItems(listOf(item.copy(lastUserInputAt = null)))
            assertNull(store.item("it_u")?.lastUserInputAt)
        } finally {
            database.close()
            file.delete()
        }
    }

    @Test
    fun migratesToV16AndPersistsThenClearsPendingHandovers() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v16", ".sqlite").also { it.delete() }
        buildV8(file)
        var database = MatronDatabase.open(context, file)
        try {
            var store = JournalStore(database, ownSender = "user:alice")
            val cached = store.items(chat.matron.android.models.ItemsScope.All)
            assertTrue(cached.isNotEmpty())
            assertTrue(cached.all { it.handover == null })
            val handover = ItemHandover(ItemHandover.State.OFFERED, "c2", "Review changes", Instant.ofEpochMilli(60_000))
            val item = cached.first().copy(handover = handover)
            store.upsertItems(listOf(item))
            database.close()
            database = MatronDatabase.open(context, file)
            store = JournalStore(database, ownSender = "user:alice")
            assertEquals(handover, store.item(item.id)?.handover)
            assertEquals(item.originConvoID, store.item(item.id)?.originConvoID)
            store.upsertItems(listOf(item.copy(handover = null)))
            assertNull(store.item(item.id)?.handover)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_17_18: the synced archive replaces "Leave". A row hidden
    /// before the upgrade becomes archived (it shows in Archived, not in the
    /// chat list, and can be brought back); a visible row stays visible.
    @Test
    fun migratesToV18AndMovesHiddenRowsToArchived() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v18", ".sqlite").also { it.delete() }
        buildV8(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for ((id, hidden) in listOf("left" to 1, "kept" to 0)) {
                db.execSQL(
                    "INSERT INTO conversation (id, title, session_state, last_seq, snippet, created_at, " +
                        "last_activity_ts, muted, hidden, read_up_to_seq, unread_count, parent_convo_id) " +
                        "VALUES ('$id', '$id', 'done', 1, '', 1000, 1000, 0, $hidden, 0, 0, NULL)"
                )
            }
        }
        val before = System.currentTimeMillis()
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val visible = store.conversations().map { it.id }
            assertTrue("kept" in visible)
            assertTrue("left" !in visible)
            val left = store.archivedConversationsFlow().first().single()
            assertEquals("left", left.id)
            assertTrue(left.archivedAt!! >= before)
            assertEquals(false, left.hidden)
            store.setArchived(listOf("left"), archived = false)
            assertTrue("left" in store.conversations().map { it.id })
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_18_19: `conversation.participant_convos`. A cached room
    /// survives with no participant list (no rooms listed), and the new
    /// column takes the next snapshot's list.
    @Test
    fun migratesToV19AndRoomsLearnTheirParticipantConversations() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v19", ".sqlite").also { it.delete() }
        buildV8(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "INSERT INTO conversation (id, title, session_state, last_seq, snippet, created_at, " +
                    "last_activity_ts, muted, hidden, read_up_to_seq, unread_count, parent_convo_id) " +
                    "VALUES ('room-19', '🔗 box-a ↔ box-b', 'waiting', 1, '', 1000, 1000, 0, 0, 0, 0, NULL)"
            )
        }
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            assertEquals(emptyList<String>(), store.conversation("room-19")?.participantConvoIDs)
            assertTrue(store.roomsFlow().first().none { it.id == "room-19" })
            store.refreshSummaries(
                listOf(ConvoSummaryDTO("room-19", "🔗 box-a ↔ box-b", "waiting", 2, "", 1000, participantConvos = listOf("c-a", "c-b"))),
            )
            assertTrue(store.roomsFlow().first().any { it.id == "room-19" && it.participantConvoIDs == listOf("c-a", "c-b") })
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_19_20: approval keys' step-up mark. A row cached before
    /// reads "not step-up"; the mark and subject round-trip after it, and a
    /// follow-up question's ride in the comment's meta.
    @Test
    fun migratesToV20AndKeepsTheStepUpMark() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v20", ".sqlite").also { it.delete() }
        buildV8(file)
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            val item = chat.matron.android.models.TrackerItem(
                id = "it_s", num = 3, kind = chat.matron.android.models.ItemKind.QUESTION, title = "Deploy?",
                originConvoID = "c1", stepUp = true, subject = mapOf("box" to "box-a", "op" to "deploy"),
            )
            store.upsertItems(listOf(item))
            assertEquals(true, store.item("it_s")?.stepUp)
            assertEquals(mapOf("box" to "box-a", "op" to "deploy"), store.item("it_s")?.subject)
            store.upsertItems(listOf(item.copy(stepUp = false, subject = null)))
            assertEquals(false, store.item("it_s")?.stepUp)
            assertNull(store.item("it_s")?.subject)
            val comment = chat.matron.android.models.TrackerComment(
                id = "cm_s", itemID = "it_s", author = chat.matron.android.models.ItemAuthor.AGENT, body = "Sure?",
                actions = listOf("Yes"), stepUp = true, subject = mapOf("op" to "restart"),
            )
            val back = chat.matron.android.journal.db.ItemCommentEntity.from(comment).toComment()
            assertEquals(true, back.stepUp)
            assertEquals(mapOf("op" to "restart"), back.subject)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_20_21: `item` gains `multi_select` and `chosen_actions_json`.
    /// An item cached before the upgrade reads as one-tap with no list; one
    /// written after it keeps its multi-select question and every label of
    /// its answer across a reopen. Room checks the columns against the
    /// entity at open, so a drift fails here.
    @Test
    fun migratesToV21AndKeepsMultiSelectQuestions() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v21", ".sqlite").also { it.delete() }
        buildV8(file)
        var database = MatronDatabase.open(context, file)
        try {
            var store = JournalStore(database, ownSender = "user:alice")
            val cached = store.items(chat.matron.android.models.ItemsScope.All)
            assertTrue("the fixture caches an item", cached.isNotEmpty())
            assertTrue(cached.all { !it.multiSelect && it.chosenActions.isEmpty() })
            val question = TrackerItem(
                id = "it_m", num = 98, kind = ItemKind.QUESTION, title = "Which areas?", originConvoID = "c1",
                actions = listOf("Docs", "Billing", "Search"), multiSelect = true,
                chosenActions = listOf("Docs", "Search"), chosenAction = "Docs",
            )
            store.upsertItems(listOf(question))
            database.close()
            database = MatronDatabase.open(context, file)
            store = JournalStore(database, ownSender = "user:alice")
            val stored = store.item("it_m")!!
            assertTrue(stored.multiSelect)
            assertEquals(listOf("Docs", "Search"), stored.chosenActions)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_21_22: a mission keeps the project it is filed in. A row
    /// cached before the upgrade reads as unfiled until its next fetch.
    @Test
    fun migratesToV22AndMissionsKeepTheirProject() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v22", ".sqlite").also { it.delete() }
        buildV8(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "INSERT INTO mission VALUES ('ms_old', 60, 'open', 'Old mission', '', NULL, NULL, 0, 'c1', 0, " +
                    "'agent', 1000, 1000, NULL, NULL, 0, 0, 0, 0, NULL)"
            )
        }
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            assertNull(store.mission("ms_old")?.projectID)
            store.upsertMissions(listOf(Mission(id = "ms_new", num = 61, title = "Docs search", originConvoID = "c1", projectID = "pj_docs", projectNum = 12)))
            assertEquals("pj_docs", store.mission("ms_new")?.projectID)
            assertEquals(12, store.mission("ms_new")?.projectNum)
        } finally {
            database.close()
            file.delete()
        }
    }

    /// MIGRATION_22_23: the queue of attachments waiting to be sent is a new
    /// table; a text message queued before the upgrade is still there.
    @Test
    fun migratesToV23AndAttachmentsCanBeQueued() = runBlocking {
        val file = File.createTempFile("migration-test-v8-v23", ".sqlite").also { it.delete() }
        buildV8(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("INSERT INTO outbox VALUES ('T_old', 'c1', 'queued before', 1, 'queued', 0, NULL)")
        }
        val database = MatronDatabase.open(context, file)
        try {
            val store = JournalStore(database, ownSender = "user:alice")
            assertEquals(listOf("T_old"), store.outboxPending().map { it.localID })
            assertTrue(store.mediaOutboxPending().isEmpty())
            store.mediaOutboxInsert(
                listOf(
                    chat.matron.android.journal.db.MediaOutboxEntity(
                        localID = "M1", convoID = "c1", createdAt = 2, position = 0, file = "M1.m4a", type = "file",
                        name = "voice-note.m4a", contentType = "audio/mp4", size = 3, caption = "hi",
                        batchID = null, batchIndex = null, batchTotal = null, blobRef = null,
                        state = "queued", attempts = 0, lastError = null,
                    )
                )
            )
            store.mediaOutboxSetBlobRef("M1", "b1")
            assertEquals("b1", store.mediaOutboxPending().single().blobRef)
            assertTrue("index_media_outbox_convo_id" in indexNames(database, "media_outbox"))
        } finally {
            database.close()
            file.delete()
        }
    }

    /// `open(onOpened:)` reports how long the migration chain took on the
    /// open that ran it (the launch timeline's nested `migration` interval)
    /// and `null` on a later open of the same, now up-to-date file.
    @Test
    fun openReportsMigrationDurationOnceAndNullOnReopen() = runBlocking {
        val file = File.createTempFile("migration-test-timing", ".sqlite").also { it.delete() }
        buildV6(file)
        var reported: Long? = -1
        val database = MatronDatabase.open(context, file) { reported = it }
        try {
            JournalStore(database, ownSender = "user:alice").cursor() // forces the lazy open
            assertNotNull("the v6 → v14 chain ran on this open, so a duration is reported", reported)
            assertTrue("a duration, not the sentinel", (reported ?: -1) >= 0)
        } finally {
            database.close()
        }
        reported = -1
        val reopened = MatronDatabase.open(context, file) { reported = it }
        try {
            JournalStore(reopened, ownSender = "user:alice").cursor()
            assertNull("reopening an up-to-date store runs no migrations", reported)
        } finally {
            reopened.close()
            file.delete()
        }
    }
}
