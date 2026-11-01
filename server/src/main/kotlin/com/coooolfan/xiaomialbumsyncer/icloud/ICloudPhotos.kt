package com.coooolfan.xiaomialbumsyncer.icloud

import com.coooolfan.xiaomialbumsyncer.model.*
import com.fasterxml.jackson.databind.JsonNode
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.HexFormat

private const val MAX_CONSECUTIVE_REPEATED_ASSET_PAGES = 5

@Managed
class ICloudPhotos(private val accounts: ICloudAccountService) {
    private val log = LoggerFactory.getLogger(ICloudPhotos::class.java)

    fun fetchAlbums(accountId: Long): List<Album> = accounts.withClient(accountId) { fetchAlbums(accountId, it) }

    internal fun fetchAlbums(accountId: Long, client: ICloudClient): List<Album> {
        val zones = client.cloud("zones/list", emptyMap<String, String>()).path("zones")
            .filterNot { it.path("deleted").asBoolean() }.map { it.at("/zoneID/zoneName").asText() }
            .filter { it == "PrimarySync" || it.startsWith("SharedSync-") }
        require(zones.isNotEmpty()) { "iCloud 照片图库不可用，请检查网页数据访问和高级数据保护设置" }
        return zones.flatMap { zone ->
            checkIndex(client, zone)
            val prefix = if (zone == "PrimarySync") "" else "共享图库 / "
            val result = mutableListOf(album(accountId, "${prefix}所有照片", ICloudAlbumKey(zone, "__all__")))
            result += album(accountId, "${prefix}隐藏", ICloudAlbumKey(zone, "__hidden__"))
            result += album(accountId, "${prefix}个人收藏", ICloudAlbumKey(zone, "__favorites__"))
            result += album(accountId, "${prefix}截图", ICloudAlbumKey(zone, "__screenshots__"))
            result += album(accountId, "${prefix}连拍", ICloudAlbumKey(zone, "__bursts__"))
            var marker: JsonNode? = null
            val seenMarkers = mutableSetOf<String>()
            do {
                val body = mutableMapOf<String, Any>("query" to mapOf("recordType" to "CPLAlbumByPositionLive"), "zoneID" to zoneId(zone))
                marker?.let { body["continuationMarker"] = it }
                val page = client.cloud("records/query", body)
                for (record in page.path("records")) {
                    val name = record.path("recordName").asText()
                    if (name in setOf("----Root-Folder----", "----Project-Root-Folder----") || field(record, "isDeleted").asBoolean()) continue
                    val title = decodeName(field(record, "albumNameEnc").asText()).ifBlank { name }
                    result += album(accountId, prefix + title, ICloudAlbumKey(zone, name))
                }
                marker = page.get("continuationMarker")?.takeUnless { it.isNull }
                if (marker != null) require(seenMarkers.add(marker.toString())) { "iCloud 相册分页没有推进" }
            } while (marker != null)
            fetchAlbumCounts(result, client)
        }
    }

    fun fetchAlbumCounts(albums: List<Album>): List<Album> {
        if (albums.isEmpty()) return emptyList()
        require(albums.all { it.accountId == albums.first().accountId })
        return accounts.withClient(albums.first().accountId) { fetchAlbumCounts(albums, it) }
    }

    internal fun fetchAlbumCounts(albums: List<Album>, client: ICloudClient): List<Album> =
        albums.groupBy { ICloudAlbumKey.decode(it.remoteKey).zone }.flatMap { (zone, selected) ->
            selected.chunked(200).flatMap { batch ->
                val queries = batch.map { entry ->
                    mapOf("resultsLimit" to 1, "zoneWide" to true, "zoneID" to zoneId(zone),
                        "query" to mapOf("recordType" to "HyperionIndexCountLookup", "filterBy" to mapOf(
                            "fieldName" to "indexCountID", "comparator" to "IN", "fieldValue" to mapOf(
                                "type" to "STRING_LIST", "value" to listOf(ICloudAlbumKey.decode(entry.remoteKey).countIndex())))))
                }
                val counts = client.cloud("internal/records/query/batch", mapOf("batch" to queries)).path("batch")
                require(counts.isArray && counts.size() == batch.size) { "iCloud 相册计数响应不完整" }
                batch.mapIndexed { index, entry ->
                    val response = counts[index]
                    val records = response.path("records")
                    val count = field(records.path(0), "itemCount")
                    Album(entry) {
                        assetCount = count.takeIf {
                            response.path("serverErrorCode").asText().isBlank() && records.isArray && records.size() == 1 &&
                                records[0].path("serverErrorCode").asText().isBlank() &&
                                it.isIntegralNumber && it.canConvertToLong() && it.asLong() >= 0
                        }?.asLong()
                    }
                }
            }
        }

    fun fetchAssets(album: Album, handler: (List<Asset>) -> Unit): Long = accounts.withClient(album.accountId) { fetchAssets(album, it, handler) }

    internal fun fetchAssets(album: Album, client: ICloudClient, handler: (List<Asset>) -> Unit): Long {
        val ref = ICloudAlbumKey.decode(album.remoteKey)
        log.info("iCloud 资产枚举开始 accountId={} albumId={} zone={} queryType={}", album.accountId, album.id, ref.zone, ref.queryType())
        checkIndex(client, ref.zone)
        var rank = 0L
        var total = 0L
        var consecutiveRepeatedPages = 0
        val seen = mutableSetOf<String>()
        while (true) {
            val filters = mutableListOf(filter("startRank", "INT64", rank), filter("direction", "STRING", "ASCENDING"))
            val smartAlbum = ref.smartAlbum()
            if (smartAlbum != null) filters += filter("smartAlbum", "STRING", smartAlbum)
            else if (!ref.albumId.startsWith("__")) filters += filter("parentId", "STRING", ref.albumId)
            val page = client.cloud("records/query", mapOf("query" to mapOf("recordType" to ref.queryType(), "filterBy" to filters),
                "resultsLimit" to 200, "zoneID" to zoneId(ref.zone)))
            val records = page.path("records").toList()
            val assets = records.filter { it.path("recordType").asText() == "CPLAsset" }
            log.info("iCloud 资产分页 accountId={} albumId={} rank={} records={} assets={}", album.accountId, album.id, rank, records.size, assets.size)
            if (assets.isEmpty()) break

            // 智能相册的 rank 可能有空位，继续按该页返回的资产数移动，允许短暂的分页重叠。
            val newAssets = assets.filter { seen.add(it.path("recordName").asText()) }
            val repeated = assets.size - newAssets.size
            if (repeated > 0) log.warn("iCloud 相册 {} 在 startRank={} 处的分页重复出现 {} 个资产，已跳过", album.name, rank, repeated)
            if (newAssets.isEmpty()) {
                consecutiveRepeatedPages++
                check(consecutiveRepeatedPages < MAX_CONSECUTIVE_REPEATED_ASSET_PAGES) {
                    "iCloud 相册 ${album.name} 在 startRank=$rank 处已连续 $consecutiveRepeatedPages 页没有新资产，终止枚举"
                }
                rank += assets.size
                continue
            }
            consecutiveRepeatedPages = 0

            val masters = records.filter { it.path("recordType").asText() == "CPLMaster" }.associateBy { it.path("recordName").asText() }
            val missing = newAssets.map { field(it, "masterRef").path("recordName").asText() }.filterNot(masters::containsKey).distinct()
            val allMasters = masters + if (missing.isEmpty()) emptyMap() else lookupRecords(client, ref.zone, missing).associateBy { it.path("recordName").asText() }
            val rows = newAssets.flatMap { asset ->
                val masterName = field(asset, "masterRef").path("recordName").asText()
                val master = allMasters[masterName] ?: error("iCloud 资产缺少原件记录")
                parseResources(album, asset, master)
            }
            handler(rows)
            log.info("iCloud 资产分页已保存 accountId={} albumId={} rank={} resources={} missingMasters={}", album.accountId, album.id, rank, rows.size, missing.size)
            total += rows.size
            rank += assets.size
        }
        log.info("iCloud 资产枚举完成 accountId={} albumId={} resources={}", album.accountId, album.id, total)
        return total
    }

    fun fetchIncremental(albums: List<Album>, cursor: String?, handler: (List<Asset>) -> Unit, commitCursor: (String) -> Unit) {
        require(albums.isNotEmpty())
        accounts.withClient(albums.first().accountId) { client ->
            fetchIncremental(albums, client, cursor, handler, commitCursor)
        }
    }

    fun download(accountId: Long, album: Album, asset: Asset, path: Path): Boolean {
        val zone = ICloudAlbumKey.decode(album.remoteKey).zone
        val key = ICloudResourceKey.decode(asset.remoteKey)
        repeat(2) { attempt ->
            val (client, url) = accounts.withClient(accountId) { client ->
                val resource = resolveResource(client, zone, key)
                val url = resource.path("downloadURL").asText()
                require(url.isNotBlank()) { "iCloud 文件没有下载地址" }
                client to url
            }
            // CDN 下载不占用账号认证锁，多个下载器可以并行传输。
            try {
                client.download(url, path)
                require(Files.size(path) == asset.size) { "iCloud 文件大小不一致，请重试下载" }
                return true
            } catch (e: ICloudApiException) {
                if (attempt != 0 || e.status !in setOf(401, 403, 410)) throw e
                log.warn("iCloud 下载地址失效，重新解析 accountId={} assetId={} status={}", accountId, asset.id, e.status)
            }
        }
        error("iCloud 下载失败")
    }

    internal fun resolveResource(client: ICloudClient, zone: String, key: ICloudResourceKey): JsonNode {
        val asset = lookupRecords(client, zone, listOf(key.assetId)).singleOrNull()
            ?: error("iCloud 资产已不可用")
        val resource = field(asset, key.resource + "Res")
        if (!resource.isMissingNode && !resource.isNull) return resource
        val masterName = field(asset, "masterRef").path("recordName").asText()
        require(masterName.isNotBlank()) { "iCloud 资产缺少原件标识" }
        val master = lookupRecords(client, zone, listOf(masterName)).singleOrNull()
            ?: error("iCloud 原件已不可用")
        return field(master, key.resource + "Res").also {
            require(!it.isMissingNode && !it.isNull) { "iCloud 文件资源已不可用" }
        }
    }

    private fun checkIndex(client: ICloudClient, zone: String) {
        val response = client.cloud("records/query", mapOf("query" to mapOf("recordType" to "CheckIndexingState"), "zoneID" to zoneId(zone)))
        val records = response.path("records")
        val record = records.path(0)
        val state = record.at("/fields/state/value")
        val serverCode = record.path("serverErrorCode").asText()
        if (serverCode.isNotBlank()) {
            log.error("iCloud 索引状态查询失败: zone={}, serverErrorCode={}, reason={}", zone, serverCode, record.path("reason"))
            error("iCloud 索引状态查询失败（错误码：$serverCode）")
        }
        if (!records.isArray || records.size() != 1 || !state.isTextual || state.asText().isBlank()) {
            log.error("iCloud 索引状态响应异常: zone={}, recordsType={}, recordsCount={}, state={}, responseFields={}, recordFields={}",
                zone, records.nodeType, records.size(), state, response.fieldNames().asSequence().toList(), record.fieldNames().asSequence().toList())
            error("iCloud 索引状态响应异常：缺少有效的索引状态，请查看服务端日志")
        }
        if (state.asText() != "FINISHED") {
            log.warn("iCloud 照片索引尚未完成: zone={}, state={}", zone, state.asText())
            error("iCloud 照片索引尚未完成（状态：${state.asText()}），请稍后重试")
        }
    }

    private fun album(accountId: Long, title: String, ref: ICloudAlbumKey): Album = Album {
        remoteKey = ref.encode()
        name = title
        assetCount = null
        lastUpdateTime = null
        shadow = false
        this.accountId = accountId
    }

}

    internal fun parseResources(album: Album, asset: JsonNode, master: JsonNode): List<Asset> {
        val recordName = asset.path("recordName").asText()
        val originalName = decodeName(field(master, "filenameEnc").asText()).ifBlank { "$recordName.bin" }
        return listOf("resOriginal", "resOriginalAlt", "resOriginalVidCompl").mapNotNull { variant ->
            val resource = field(master, variant + "Res")
            if (resource.isMissingNode || resource.isNull) return@mapNotNull null
            val checksum = resource.path("fileChecksum").asText()
            val uti = field(master, variant + "FileType").asText().ifBlank { field(master, "itemType").asText() }
            val (mime, extension) = mediaType(uti)
            val safeName = originalName.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\r\\n]"), "_")
            val stem = safeName.substringBeforeLast('.', safeName)
            val ext = if (variant == "resOriginal") safeName.substringAfterLast('.', extension) else extension
            // 内容和资源标识参与文件名，避免同名照片被 skipExistingFile 错误跳过。
            val identity = "$recordName/$variant/$checksum"
            val suffix = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()), 0, 6)
            Asset {
                remoteKey = ICloudResourceKey(recordName, variant).encode()
                fileName = "${stem}_$suffix.$ext"
                type = if (mime.startsWith("video/")) AssetType.VIDEO else AssetType.IMAGE
                recordingType = null
                dateTaken = Instant.ofEpochMilli(field(asset, "assetDate").asLong())
                albumId = album.id
                this.checksum = checksum
                mimeType = mime
                title = stem
                size = resource.path("size").asLong()
            }
        }
    }
    private fun decodeName(encoded: String) = runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrDefault("")
    internal fun field(record: JsonNode, key: String): JsonNode = record.path("fields").path(key).path("value")
    private fun zoneId(zone: String) = mapOf("zoneName" to zone)
    private fun filter(name: String, type: String, value: Any) = mapOf("fieldName" to name, "comparator" to "EQUALS", "fieldValue" to mapOf("type" to type, "value" to value))
    private fun mediaType(uti: String): Pair<String, String> = when (uti) {
        "public.heic", "public.heif" -> "image/heic" to "heic"
        "public.jpeg" -> "image/jpeg" to "jpg"
        "public.png" -> "image/png" to "png"
        "com.compuserve.gif" -> "image/gif" to "gif"
        "public.tiff" -> "image/tiff" to "tiff"
        "com.apple.quicktime-movie" -> "video/quicktime" to "mov"
        "public.mpeg-4" -> "video/mp4" to "mp4"
        "com.adobe.raw-image" -> "image/x-adobe-dng" to "dng"
        "com.canon.cr2-raw-image" -> "image/x-canon-cr2" to "cr2"
        "com.canon.cr3-raw-image" -> "image/x-canon-cr3" to "cr3"
        "com.sony.arw-raw-image" -> "image/x-sony-arw" to "arw"
        "com.nikon.raw-image", "com.nikon.nef-raw-image" -> "image/x-nikon-nef" to "nef"
        "com.fuji.raw-image" -> "image/x-fuji-raf" to "raf"
        else -> "application/octet-stream" to "bin"
    }

internal fun verifyICloudChecksum(path: Path, checksum: String): Boolean {
    require(checksum.isNotBlank()) { "iCloud 文件缺少校验值" }
    val encoded = Base64.getDecoder().decode(checksum)
    // CloudKit 的文件校验值包含一个算法标记字节（SHA-1 为 0x01）。
    val expected = when {
        encoded.size == 21 && encoded[0] == 1.toByte() -> encoded.copyOfRange(1, 21)
        encoded.size == 20 -> encoded
        else -> error("不支持的 iCloud 文件校验格式")
    }
    val digest = MessageDigest.getInstance("SHA-1")
    DigestInputStream(Files.newInputStream(path), digest).use {
        it.transferTo(OutputStream.nullOutputStream())
    }
    return MessageDigest.isEqual(expected, digest.digest())
}

internal fun lookupRecords(client: ICloudClient, zone: String, names: List<String>): List<JsonNode> =
    names.distinct().chunked(200).flatMap { batch ->
        val records = client.cloud("records/lookup", mapOf("zoneID" to mapOf("zoneName" to zone),
            "records" to batch.map { mapOf("recordName" to it) })).path("records")
        require(records.isArray) { "iCloud 记录查询响应无效" }
        require(batch.toSet() == records.map { it.path("recordName").asText() }.toSet()) { "iCloud 记录查询响应不完整" }
        records.filter { record ->
            val error = record.path("serverErrorCode").asText()
            require(error.isBlank() || error == "NOT_FOUND" || error == "UNKNOWN_ITEM") { "iCloud 记录查询失败：$error" }
            error.isBlank() && !record.path("deleted").asBoolean()
        }
    }
