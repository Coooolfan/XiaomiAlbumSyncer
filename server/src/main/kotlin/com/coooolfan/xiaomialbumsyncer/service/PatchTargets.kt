package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.platform.ugos.UgosStorage
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.babyfish.jimmer.sql.kt.ast.expression.valueIn
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

/** 路径去重使用独立的 SQLite 临时库。关闭后由 SQLite 回收，不改变应用数据库结构。 */
class PatchTargets private constructor(
    private val sql: KSqlClient,
    private val taskId: Long,
    private val index: Connection,
) : AutoCloseable {
    override fun close() = index.close()

    private fun capture(storage: UgosStorage) {
        index.createStatement().use {
            it.execute("PRAGMA cache_size = -512")
            it.execute("CREATE TABLE targets(path TEXT PRIMARY KEY, detail_id INTEGER NOT NULL) WITHOUT ROWID")
        }
        index.autoCommit = false
        // 一条游标查询固定本次请求的可见记录，后续新一轮的下载不会混进此次补写。
        val query = """
            SELECT d.file_path, d.id FROM crontab_history_detail d
            JOIN crontab_history h ON h.id = d.crontab_history_id
            WHERE h.crontab_id = ? AND d.download_completed = 1 AND d.sha1_verified = 1
        """.trimIndent()
        index.prepareStatement("""
            INSERT INTO targets VALUES (?, ?) ON CONFLICT(path) DO UPDATE
            SET detail_id = excluded.detail_id WHERE excluded.detail_id > targets.detail_id
        """.trimIndent()).use { insert ->
            sql.javaClient.connectionManager.execute { connection ->
                connection.prepareStatement(query).use { statement ->
                    statement.setLong(1, taskId)
                    statement.executeQuery().use { rows ->
                        while (rows.next()) {
                            insert.setString(1, Path.of(rows.getString(1)).toString())
                            insert.setLong(2, rows.getLong(2))
                            insert.executeUpdate()
                        }
                    }
                }
            }
        }
        index.commit()
        index.createStatement().use { statement ->
            statement.executeQuery("SELECT path FROM targets").use { rows ->
                while (rows.next()) storage.validate(rows.getString(1))
            }
        }
    }

    internal fun forEachBatch(consume: (Map<Path, Asset>) -> Unit) {
        index.createStatement().use { statement ->
            statement.executeQuery("SELECT detail_id, path FROM targets").use { rows ->
                while (true) {
                    val page = mutableMapOf<Long, String>()
                    while (page.size < BATCH && rows.next()) page[rows.getLong(1)] = rows.getString(2)
                    if (page.isEmpty()) break
                    // 不占用应用数据库连接等待 ExifTool。已被清理或失效的历史不再写入。
                    val details = sql.executeQuery(CrontabHistoryDetail::class) {
                        where(table.id valueIn page.keys)
                        where(table.crontabHistory.crontabId eq taskId)
                        where(table.downloadCompleted eq true)
                        where(table.sha1Verified eq true)
                        select(table.fetchBy {
                            filePath()
                            asset { type(); dateTaken() }
                        })
                    }
                    val batch = mutableMapOf<Path, Asset>()
                    for (detail in details) {
                        val path = Path.of(detail.filePath)
                        if (path.toString() == page[detail.id]) batch[path] = detail.asset
                    }
                    if (batch.isNotEmpty()) consume(batch)
                    if (page.size < BATCH) break
                }
            }
        }
    }

    internal companion object {
        const val BATCH = 128

        fun create(sql: KSqlClient, taskId: Long, storage: UgosStorage): PatchTargets {
            // 空文件名表示私有临时数据库，可溢写到磁盘，避免把全部路径保留在 JVM 堆内。
            val targets = PatchTargets(sql, taskId, DriverManager.getConnection("jdbc:sqlite:"))
            try {
                targets.capture(storage)
                return targets
            } catch (error: Throwable) {
                targets.close()
                throw error
            }
        }
    }
}
