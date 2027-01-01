package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.icloud.ICloudPhotos
import com.coooolfan.xiaomialbumsyncer.icloud.ICloudAlbumKey
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.XiaoMiApi
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.annotation.Managed
import java.nio.file.Path

/** 按账号来源分派相册查询和下载；iCloud 资源按相册成员保留独立下载历史。 */
@Managed
class CloudMediaService(private val sql: KSqlClient, private val xiaomi: XiaoMiApi, private val icloud: ICloudPhotos) {
    fun isICloud(accountId: Long): Boolean = sql.findById(ProviderAccount::class, accountId)?.provider == CloudProvider.ICLOUD
    fun fetchAlbums(accountId: Long): List<Album> = if (isICloud(accountId)) icloud.fetchAlbums(accountId) else xiaomi.fetchAllAlbums(accountId)
    fun fetchAssets(album: Album, handler: (List<Asset>) -> Unit): Long =
        if (isICloud(album.accountId)) icloud.fetchAssets(album, handler) else xiaomi.fetchAssetsByAlbumId(album, handler = handler)

    @Synchronized fun saveAssets(assets: List<Asset>): List<Asset> {
        if (assets.isEmpty()) return emptyList()
        val distinct = assets.distinctBy { Triple(it.album.id, it.remoteKey, it.checksum) }
        return sql.saveEntitiesCommand(distinct, SaveMode.UPSERT).execute().items.map { it.modifiedEntity }
    }

    fun download(accountId: Long, asset: Asset, path: Path): Boolean {
        val album = sql.executeQuery(Album::class) {
            where(table.id eq asset.album.id)
            select(table.accountId, table.remoteKey, table.account.provider)
        }.singleOrNull() ?: throw IllegalArgumentException("资产所属相册不存在")
        require(album._1 == accountId) { "资产所属账号与下载账号不一致" }
        return if (album._3 == CloudProvider.ICLOUD) {
            icloud.download(accountId, ICloudAlbumKey.decode(album._2).zone, asset, path)
        } else xiaomi.downloadAsset(accountId, asset, path)
    }
}
