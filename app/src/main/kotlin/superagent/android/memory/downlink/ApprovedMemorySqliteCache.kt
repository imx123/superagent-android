package superagent.android.memory.downlink

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.util.UUID
import superagent.android.node.NodeDigest
import superagent.android.policy.PolicyAppScope

/** An account's approved bodies and FTS5 index, committed together in one private SQLite database. */
internal class ApprovedMemorySqliteCache(private val file: File) : ApprovedMemoryCache {
    override val partitionKey: String get() = checkNotNull(file.parentFile).name
    private val initialization = Any()
    private var initialized = false

    override fun claim(): String = database { db ->
        val token = UUID.randomUUID().toString()
        db.execute("UPDATE sync_state SET owner = ? WHERE id = 1", token)
        token
    }

    override fun release(token: String) {
        database { db -> db.execute("UPDATE sync_state SET owner = '' WHERE id = 1 AND owner = ?", token) }
    }

    override fun view(): ApprovedMemoryView {
        if (!file.exists()) return ApprovedMemoryView("", emptyList())
        return database { db ->
            db.transaction("BEGIN") {
                val snapshot = db.scalar("SELECT snapshot FROM sync_state WHERE id = 1").orEmpty()
                val records = db.prepare("SELECT $COLUMNS FROM approved_memory ORDER BY memory_id").use { statement ->
                    buildList { while (statement.step()) add(statement.record()) }
                }
                ApprovedMemoryView(snapshot, records)
            }
        }
    }

    override fun count(): Int =
        if (!file.exists()) 0
        else database { db ->
            db.prepare("SELECT count(*) FROM approved_memory").use { statement ->
                if (statement.step()) statement.getLong(0).toInt() else 0
            }
        }

    override fun commit(snapshot: String, records: List<ApprovedMemoryRecord>, token: String): Boolean = database { db ->
        db.transaction("BEGIN IMMEDIATE") {
            if (db.scalar("SELECT owner FROM sync_state WHERE id = 1") != token) return@transaction false

            val retained = records.associateBy { it.memoryId }
            val previous = db.prepare("SELECT $COLUMNS FROM approved_memory").use { statement ->
                buildMap { while (statement.step()) statement.record().let { put(it.memoryId, it) } }
            }

            db.prepare("DELETE FROM approved_memory WHERE memory_id = ?").use { statement ->
                for ((id, record) in previous) {
                    if (retained[id] == record) continue
                    statement.bindText(1, id)
                    statement.step()
                    statement.reset()
                }
            }

            db.prepare("""
                INSERT INTO approved_memory (memory_id, fingerprint, scope_type, scope_id, content, search_tokens)
                VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent()).use { statement ->
                for (record in records) {
                    if (previous[record.memoryId] == record) continue
                    statement.bindText(1, record.memoryId)
                    statement.bindText(2, record.fingerprint)
                    statement.bindText(3, record.scopeType.wire)
                    statement.bindText(4, record.scopeId)
                    statement.bindText(5, record.content)
                    statement.bindText(6, ApprovedMemoryTokens.of(record.content).distinct().joinToString(" "))
                    statement.step()
                    statement.reset()
                }
            }

            db.execute("UPDATE sync_state SET snapshot = ? WHERE id = 1", snapshot)
            true
        }
    }

    override fun search(query: String, access: ApprovedMemoryAccess, limit: Int): List<ApprovedMemoryHit> {
        if (!file.exists()) return emptyList()
        val tokens = ApprovedMemoryTokens.of(query)
        if (tokens.isEmpty()) return emptyList()
        val arguments = mutableListOf(tokens.distinct().joinToString(" OR ") { "\"$it\"" })
        val scopes = mutableListOf<String>()
        if (access.userGlobal) scopes += "(m.scope_type = 'user_global' AND m.scope_id = 'global')"
        addScope(scopes, arguments, ApprovedMemoryScopeType.NODE_ENV, access.nodeEnvScopeIds)
        addScope(scopes, arguments, ApprovedMemoryScopeType.PROJECT, access.projectScopeIds)
        if (scopes.isEmpty()) return emptyList()

        val records = database { db ->
            db.prepare("""
                SELECT m.memory_id, m.fingerprint, m.scope_type, m.scope_id, m.content
                FROM approved_memory_fts JOIN approved_memory AS m ON m.row_id = approved_memory_fts.rowid
                WHERE approved_memory_fts MATCH ? AND (${scopes.joinToString(" OR ")})
            """.trimIndent()).use { statement ->
                arguments.forEachIndexed { index, argument -> statement.bindText(index + 1, argument) }
                buildList { while (statement.step()) add(statement.record()) }
            }
        }
        return ApprovedMemoryIndex.build(records).search(query, access, limit)
    }

    private fun addScope(
        conditions: MutableList<String>,
        arguments: MutableList<String>,
        type: ApprovedMemoryScopeType,
        ids: Set<String>,
    ) {
        if (ids.isEmpty()) return
        arguments += type.wire
        if (ApprovedMemoryAccess.ANY_SCOPE in ids) {
            conditions += "m.scope_type = ?"
        } else {
            conditions += "(m.scope_type = ? AND m.scope_id IN (${ids.joinToString(", ") { "?" }}))"
            arguments.addAll(ids)
        }
    }

    private fun <T> database(work: (SQLiteConnection) -> T): T {
        try {
            val parent = checkNotNull(file.parentFile)
            check(parent.isDirectory || parent.mkdirs() || parent.isDirectory)
            return BundledSQLiteDriver().open(file.absolutePath).use { connection ->
                connection.execute("PRAGMA busy_timeout = 3000")
                connection.execute("PRAGMA secure_delete = ON")
                synchronized(initialization) {
                    if (!initialized) {
                        connection.transaction("BEGIN IMMEDIATE") {
                            schema.forEach { sql -> connection.execute(sql) }
                        }
                        initialized = true
                    }
                }
                work(connection)
            }
        } catch (failure: Exception) {
            throw ApprovedMemoryStoreException("Could not read or write the approved memory cache", failure)
        }
    }

    private fun SQLiteStatement.record() = ApprovedMemoryRecord(
        memoryId = getText(0),
        fingerprint = getText(1),
        scopeType = checkNotNull(ApprovedMemoryScopeType.of(getText(2))),
        scopeId = getText(3),
        content = getText(4),
    )

    private fun SQLiteConnection.scalar(sql: String): String? = prepare(sql).use { statement ->
        if (statement.step()) statement.getText(0) else null
    }

    private fun SQLiteConnection.execute(sql: String, vararg arguments: String) {
        prepare(sql).use { statement ->
            arguments.forEachIndexed { index, argument -> statement.bindText(index + 1, argument) }
            while (statement.step()) Unit
        }
    }

    private fun <T> SQLiteConnection.transaction(begin: String, work: () -> T): T {
        execute(begin)
        try {
            val result = work()
            execute("COMMIT")
            return result
        } catch (failure: Throwable) {
            runCatching { execute("ROLLBACK") }
            throw failure
        }
    }

    companion object {
        private const val COLUMNS = "memory_id, fingerprint, scope_type, scope_id, content"

        internal val schema = listOf(
            """
                CREATE TABLE IF NOT EXISTS sync_state (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    owner TEXT NOT NULL DEFAULT '',
                    snapshot TEXT NOT NULL DEFAULT ''
                )
            """.trimIndent(),
            "INSERT OR IGNORE INTO sync_state (id) VALUES (1)",
            """
                CREATE TABLE IF NOT EXISTS approved_memory (
                    row_id INTEGER PRIMARY KEY,
                    memory_id TEXT NOT NULL UNIQUE,
                    fingerprint TEXT NOT NULL,
                    scope_type TEXT NOT NULL,
                    scope_id TEXT NOT NULL,
                    content TEXT NOT NULL,
                    search_tokens TEXT NOT NULL
                )
            """.trimIndent(),
            """
                CREATE VIRTUAL TABLE IF NOT EXISTS approved_memory_fts USING fts5(
                    search_tokens, content='approved_memory', content_rowid='row_id',
                    tokenize='unicode61 remove_diacritics 0'
                )
            """.trimIndent(),
            "INSERT INTO approved_memory_fts (approved_memory_fts, rank) VALUES ('secure-delete', 1)",
            """
                CREATE TRIGGER IF NOT EXISTS approved_memory_insert AFTER INSERT ON approved_memory BEGIN
                    INSERT INTO approved_memory_fts (rowid, search_tokens) VALUES (NEW.row_id, NEW.search_tokens);
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS approved_memory_delete AFTER DELETE ON approved_memory BEGIN
                    INSERT INTO approved_memory_fts (approved_memory_fts, rowid, search_tokens)
                    VALUES ('delete', OLD.row_id, OLD.search_tokens);
                END
            """.trimIndent(),
        )

        fun open(context: Context, endpoint: String, nodeId: String): ApprovedMemorySqliteCache {
            val origin = PolicyAppScope.originOf(endpoint)
            val account = NodeDigest.sha256Hex("superagent.approved.memory.partition.v1|$origin|${nodeId.trim()}")
            return ApprovedMemorySqliteCache(File(context.noBackupFilesDir, "approved-memory/$account/cache.sqlite"))
        }
    }
}
