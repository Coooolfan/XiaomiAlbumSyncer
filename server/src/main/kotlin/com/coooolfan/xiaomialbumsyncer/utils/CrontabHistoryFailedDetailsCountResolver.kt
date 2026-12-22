package com.coooolfan.xiaomialbumsyncer.utils

import com.coooolfan.xiaomialbumsyncer.model.CrontabHistoryDetail
import com.coooolfan.xiaomialbumsyncer.model.crontabHistoryId
import com.coooolfan.xiaomialbumsyncer.model.downloadCompleted
import com.coooolfan.xiaomialbumsyncer.model.exifFilled
import com.coooolfan.xiaomialbumsyncer.model.fsTimeUpdated
import com.coooolfan.xiaomialbumsyncer.model.sha1Verified
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.KTransientResolver
import org.babyfish.jimmer.sql.kt.ast.expression.count
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.babyfish.jimmer.sql.kt.ast.expression.or
import org.babyfish.jimmer.sql.kt.ast.expression.valueIn
import org.noear.solon.annotation.Managed

internal fun queryFailedDetailsCountByHistoryIds(
    sql: KSqlClient,
    historyIds: Collection<Long>,
): Map<Long, Long> {
    val idsSet = historyIds.toSet()
    if (idsSet.isEmpty()) return emptyMap()
    return sql.createQuery(CrontabHistoryDetail::class) {
        where(table.crontabHistoryId valueIn idsSet)
        where(
            or(
                table.downloadCompleted eq false,
                table.sha1Verified eq false,
                table.exifFilled eq false,
                table.fsTimeUpdated eq false,
            )
        )
        groupBy(table.crontabHistoryId)
        select(
            table.crontabHistoryId,
            count(table),
        )
    }.execute().associate { it._1 to it._2 }
}

@Managed
class CrontabHistoryFailedDetailsCountResolver(private val sql: KSqlClient) : KTransientResolver<Long, Long> {

    override fun resolve(ids: Collection<Long>): Map<Long, Long> {
        val idsSet = ids.toSet()
        val counts = queryFailedDetailsCountByHistoryIds(sql, idsSet)
        return idsSet.associateWith { counts[it] ?: 0L }
    }
}
