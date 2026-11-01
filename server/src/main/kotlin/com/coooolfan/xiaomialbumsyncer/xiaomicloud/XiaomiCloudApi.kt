package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import com.coooolfan.xiaomialbumsyncer.config.XiaomiApiProperties
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.utils.*
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.e2ee.GalleryBlockDownloader
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.e2ee.XiaomiE2eeService
import com.fasterxml.jackson.databind.JsonNode
import okhttp3.FormBody
import okhttp3.Request
import org.noear.solon.Solon
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter.BASIC_ISO_DATE
import kotlin.io.path.Path

private val XIAOMI_ALBUM_NAME_BY_ID = mapOf(
    1L to "相机",
    2L to "屏幕截图",
    1000L to "隐私相册",
)

@Managed
class XiaomiCloudApi(private val tokenManager: XiaomiTokenManager) {

    @Inject
    private lateinit var apiProperties: XiaomiApiProperties

    @Inject
    private lateinit var e2ee: XiaomiE2eeService

    private val log = LoggerFactory.getLogger(XiaomiCloudApi::class.java)

    fun fetchAllAlbums(accountId: Long): List<Album> {
        val allAlbums = mutableListOf<Album>()
        var pageNum = 0
        var hasMorePages = true

        while (hasMorePages) {
            val responseTree = getJson(accountId, apiProperties.url("gallery/user/album/list?ts=${System.currentTimeMillis()}&pageNum=$pageNum&pageSize=10&isShared=false&numOfThumbnails=1"))
            val albumArrayJson = responseTree.at("/data/albums")

            log.info("解析第 ${pageNum + 1} 页相册数据，此页共 ${albumArrayJson.size()} 个相册")
            // 处理当前页数据
            for (albumJson in albumArrayJson) {
                val albumId = albumJson.get("albumId").asLong()
                allAlbums.add(Album {
                    remoteKey = albumId.toString()
                    name = XIAOMI_ALBUM_NAME_BY_ID[albumId]
                        ?: albumJson.get("name")?.asText()
                        ?: "Unknown Album"
                    assetCount = albumJson.get("mediaCount")?.asLong()
                    lastUpdateTime = albumJson.get("lastUpdateTime")?.let { Instant.ofEpochMilli(it.asLong()) }
                    this.accountId = accountId
                    shadow = false
                })
            }

            // 检查是否还有更多页面
            hasMorePages = !responseTree.at("/data/isLastPage").asBoolean()
            pageNum++
        }

        allAlbums.add(Album {
            remoteKey = "-1"
            name = "录音"
            assetCount = null
            lastUpdateTime = null
            shadow = false
            this.accountId = accountId
        })

        return allAlbums.toList() // 返回不可变列表
    }

    /**
     * 流式获取相册资源，每获取一页就调用 handler 处理，避免大相册内存溢出
     * @return 总资源数量
     */
    fun fetchAssetsByAlbumId(album: Album, day: LocalDate? = null, handler: (List<Asset>) -> Unit): Long {
        var totalCount = 0L
        var pageNum = 0
        var hasMorePages = true
        val pageSize = if (album.isXiaomiRecordingAlbum()) 500 else 200

        val urlDayParams =
            if (day == null) "" else "&startDate=${day.format(BASIC_ISO_DATE)}&endDate=${day.format(BASIC_ISO_DATE)}"

        while (hasMorePages) {
            val url =
                if (album.isXiaomiRecordingAlbum())
                    apiProperties.url("sfs/ns/recorder/dir/0/list?ts=${System.currentTimeMillis()}&limit=$pageSize&offset=${pageNum * pageSize}")
                else
                    apiProperties.url("gallery/user/galleries?ts=${System.currentTimeMillis()}&pageNum=$pageNum&pageSize=$pageSize&albumId=${album.remoteKey}")


            val responseTree = getJson(album.accountId, url + urlDayParams)
            val assetArrayJson =
                if (album.isXiaomiRecordingAlbum())
                    responseTree.at("/data/list")
                else
                    responseTree.at("/data/galleries")

            log.info("解析用户 ${album.accountId} 的相册 ${album.name} ID=${album.remoteKey}${if (day != null) " day=$day" else ""} 第 ${pageNum + 1} 页数据，此页共 ${assetArrayJson.size()} 个资源")

            // 处理当前页数据
            val pageAssets = assetArrayJson.map { parseJsonNode(it, album) }

            // 立即处理这一页，避免累积
            handler(pageAssets)
            totalCount += pageAssets.size


            hasMorePages = shouldFetchNextAssetPage(
                audioAlbum = album.isXiaomiRecordingAlbum(),
                assetCount = assetArrayJson.size(),
                pageSize = pageSize,
                isLastPage = responseTree.at("/data/isLastPage").asBoolean(),
            )
            pageNum++
        }

        return totalCount
    }

    fun fetchAlbumTimeline(accountId: Long, albumId: Long): AlbumTimeline {
        val responseTree = getJson(accountId, apiProperties.url("gallery/user/timeline?ts=${System.currentTimeMillis()}&albumId=$albumId"))
        val indexHash = responseTree.at("/data/indexHash").asText()
        val dayCountMap = responseTree.at("/data/dayCount").properties().asSequence().map {
            LocalDate.parse(it.key, BASIC_ISO_DATE) to it.value.asLong()
        }.toMap()
        log.info("从远程解析相册 ID=$albumId 时间线")
        return AlbumTimeline(indexHash, dayCountMap)
    }

    /**
     * 获取相册摘要快照（/gallery/album/full）。
     *
     * 注意：小米云端该接口存在明显的异步缓存延迟（实测可达数十分钟至数小时），
     * 仅用于尽力刷新相册资产总数（totalImageCount），切勿作为位点同步或云端推送触发的门禁。
     */
    fun fetchAlbumSyncSnapshot(accountId: Long): List<AlbumSyncInfo> {
        val responseTree = getJson(accountId, apiProperties.url("gallery/album/full?ts=${System.currentTimeMillis()}"))
        responseTree.throwIfBizError()

        return responseTree.at("/data/albums").mapNotNull {
            val albumId = it.get("albumId")?.asLong() ?: return@mapNotNull null
            AlbumSyncInfo(
                albumId = albumId,
                totalImageCount = it.path("totalImageCount").asLong(),
            )
        }
    }

    /**
     * 按位点拉取单个相册的资产记录页（/gallery/allitems）。
     * @param tag 续拉位点（服务端返回的 syncTag 原样回传），"0" 表示从相册头部全量回放
     */
    fun fetchAllItemsPage(accountId: Long, album: Album, tag: String): AllItemsPage {
        val responseTree = getJson(
            accountId,
            apiProperties.url(
                "gallery/allitems?ts=${System.currentTimeMillis()}" +
                    "&groupId=${album.remoteKey}&tag=$tag&limit=200&simpleResult=false"
            )
        )
        responseTree.throwIfBizError()

        val data = responseTree.at("/data")
        val content = data.get("content") ?: throw IllegalStateException("allitems 响应缺少 data.content")
        val assets = content
            // 归档语义：删除记录不进入下载队列，已归档的本地文件保留
            .filter { it.get("status")?.asText().let { s -> s == null || s == "custom" } }
            .map { parseJsonNode(it, album) }

        log.info("小米位点分页 accountId={} albumId={} records={} assets={} lastPage={} cursorAdvanced={}",
            accountId, album.id, content.size(), assets.size, data.path("lastPage").asBoolean(true), tag != data.path("syncTag").asText())
        return AllItemsPage(
            syncTag = data.requiredText("syncTag"),
            lastPage = data.path("lastPage").asBoolean(true),
            assets = assets,
        )
    }

    /**
     * 按全局位点拉取全库跨相册实时增量流（/gallery/allitems?groupId=0）。
     *
     * 传空 [albumsByRemoteKey] 时仅收集变更涉及的相册水位（用于 MiPush 实时预检），不构造 Asset 实体。
     */
    fun fetchGlobalAllItemsPage(
        accountId: Long,
        albumsByRemoteKey: Map<String, Album>,
        tag: String,
    ): GlobalAllItemsPage {
        val responseTree = getJson(
            accountId,
            apiProperties.url(
                "gallery/allitems?ts=${System.currentTimeMillis()}" +
                    "&groupId=0&tag=$tag&limit=200&simpleResult=false"
            )
        )
        responseTree.throwIfBizError()

        val data = responseTree.at("/data")
        return parseGlobalAllItemsData(data, albumsByRemoteKey)
    }

    fun downloadAsset(accountId: Long, asset: Asset, targetPath: Path): Boolean {
        val url =
            if (asset.type == AssetType.AUDIO)
                apiProperties.url("sfs/ns/recorder/file/${asset.remoteKey.toLong()}/cb/dl_sfs_cb_${System.currentTimeMillis()}_0/storage?ts=${System.currentTimeMillis()}")
            else
                apiProperties.url("gallery/${if (asset.type == AssetType.VIDEO) "video" else "image"}/storage?ts=${System.currentTimeMillis()}&id=${asset.remoteKey.toLong()}")

        // 1. 获取 OSS URL
        val fetchOssUrlJson = getJson(accountId, url)

        // 与官方前端约定一致：只有 code == 0 才是成功，其余一律视为失败
        val codeNode = fetchOssUrlJson.at("/code")
        check(codeNode.isIntegralNumber) { "storage 响应缺少业务状态码" }
        val code = codeNode.asInt()
        if (code != 0) {
            val retriable = fetchOssUrlJson.at("/retriable").asBoolean()
            val reason = fetchOssUrlJson.at("/description").asText()
                .ifBlank { fetchOssUrlJson.at("/reason").asText() }
            if (retriable || code != (if (asset.type == AssetType.AUDIO) 50202 else 50050)) {
                // 瞬时错误，抛异常交给流水线在下一个周期重试
                throw IllegalStateException("小米返回错误码 $code ($reason), retriable=true")
            }
            // 文件已被删除或不可下载（如相册 code=50050、录音 code=50202，retriable=false），
            // 跳过并标记为完成，避免后续周期反复请求
            log.warn(
                "文件: {} id: {} 不可下载: code={} retriable=false ({}), 跳过下载",
                asset.fileName,
                asset.id,
                code,
                reason
            )
            return false
        }

        val data = fetchOssUrlJson.path("data")
        log.info("小米存储路由 accountId={} assetId={} type={} expectedBytes={} blockStorage={} encrypted={} blocks={}",
            accountId, asset.id, asset.type, asset.size, data.has("kss"), data.hasNonNull("encryptInfo"), data.at("/kss/blocks").size())
        if (asset.type != AssetType.AUDIO && data.has("kss")) {
            GalleryBlockDownloader().download(data, targetPath, asset.size, asset.checksum, downloadId = "$accountId:${asset.id}") { version -> e2ee.appKey(accountId, version) }
            return true
        }
        check(!data.hasNonNull("encryptInfo")) { "加密相册响应缺少文件块，无法下载" }
        val ossUrl = fetchOssUrlJson.at("/data/url").asText()
        if (!ossUrl.startsWith("http")) {
            // code=0 却缺少合法下载地址属于反常响应，记录原始响应体后抛异常等待重试
            log.warn("文件: {} id: {} 的 storage 响应缺少下载地址", asset.fileName, asset.id)
            throw IllegalStateException("storage 响应缺少合法的 data.url")
        }

        // 2. 请求签名直链
        val fetchSignedUrlReq = Request.Builder().url(ossUrl).ua().get().build()
        val fetchSignedUrlJson = client().executeWithRetry(fetchSignedUrlReq).use { resp ->
            throwIfNotSuccess(resp.code)
            Solon.context().objectMapper.readJsonpTree(resp.body)
        }

        // 3. 下载文件
        val downloadUrl = fetchSignedUrlJson.get("url").asText()
        val downloadMeta = fetchSignedUrlJson.get("meta").asText()
        val formBody = FormBody.Builder()
            .add("meta", downloadMeta)
            .build()
        val downloadReq = Request.Builder().url(downloadUrl).ua().post(formBody).build()
        client().executeWithRetry(downloadReq).use { downloadResp ->
            throwIfNotSuccess(downloadResp.code)
            // 4. 保存文件
            downloadResp.body.saveToFile(targetPath)
        }

        return true
    }

    // 读完即关闭响应，避免后续 saveToFile 等长耗时操作期间占用连接（okhttp3 会报 warning）
    private fun getJson(accountId: Long, url: String): JsonNode {
        val started = System.nanoTime()
        val req = Request.Builder()
            .url(url)
            .ua()
            .authHeader(tokenManager.getAuthPair(accountId))
            .get()
            .build()
        log.info("小米 API 开始 accountId={} endpoint={}", accountId, req.url.encodedPath)
        return client().executeWithRetry(req).use { res ->
            log.info("小米 API 响应 accountId={} endpoint={} status={} elapsedMs={}",
                accountId, req.url.encodedPath, res.code, (System.nanoTime() - started) / 1_000_000)
            if (res.code == 401) tokenManager.invalidateToken(accountId)
            throwIfNotSuccess(res.code)
            Solon.context().objectMapper.readTree(res.body).also {
                log.info("小米 API 业务结果 accountId={} endpoint={} code={} dataType={}",
                    accountId, req.url.encodedPath, it.path("code").asText(), it.path("data").nodeType)
            }
        }
    }

    private fun parseJsonNode(jsonNode: JsonNode, album: Album): Asset =
        parseXiaomiAssetNode(jsonNode, album)
}

internal fun parseGlobalAllItemsData(
    data: JsonNode,
    albumsByRemoteKey: Map<String, Album>,
): GlobalAllItemsPage {
    val content = data.get("content") ?: throw IllegalStateException("allitems 响应缺少 data.content")
    val latestTagByGroupId = LinkedHashMap<String, Long?>()
    val assets = mutableListOf<Asset>()

    for (node in content) {
        // 系统相册返回 JSON 数字，用户相册返回 JSON 字符串，统一按文本读取
        val groupId = node.get("groupId")?.asText()?.takeIf { it.isNotBlank() } ?: continue
        val itemTag = node.get("tag")?.asText()?.toLongOrNull()
        if (!latestTagByGroupId.containsKey(groupId)) {
            latestTagByGroupId[groupId] = itemTag
        } else {
            val prev = latestTagByGroupId[groupId]
            latestTagByGroupId[groupId] = if (prev != null && itemTag != null) maxOf(prev, itemTag) else null
        }

        val album = albumsByRemoteKey[groupId] ?: continue
        val status = node.get("status")?.asText()
        if (status == null || status == "custom") {
            assets.add(parseXiaomiAssetNode(node, album))
        }
    }

    return GlobalAllItemsPage(
        syncTag = data.requiredText("syncTag"),
        lastPage = data.path("lastPage").asBoolean(true),
        latestTagByGroupId = latestTagByGroupId,
        assets = assets,
    )
}

internal fun parseXiaomiAssetNode(jsonNode: JsonNode, album: Album): Asset {
    return when (album.isXiaomiRecordingAlbum()) {
        false -> {
            val fullFileName = jsonNode.get("fileName").asText()

            Asset {
                remoteKey = jsonNode.get("id").asLong().toString()
                recordingType = null
                fileName = fullFileName
                type = AssetType.valueOf(jsonNode.get("type").asText().uppercase())
                dateTaken = Instant.ofEpochMilli(jsonNode.get("dateTaken").asLong())
                albumId = album.id
                checksum = jsonNode.get("sha1").asText()
                mimeType = jsonNode.get("mimeType").asText()
                title = jsonNode.get("title")?.asText() ?: fullFileName.substringBeforeLast('.')
                size = jsonNode.get("size")?.asLong() ?: 0L
            }
        }

        true -> {
            val name = jsonNode.get("name").asText()
            val recordingName = parseXiaomiRecordingName(name)
            Asset {
                remoteKey = jsonNode.get("id").asLong().toString()
                this.fileName = recordingName.fileName
                this.type = AssetType.AUDIO
                this.recordingType = recordingName.recordingType
                this.dateTaken = Instant.ofEpochMilli(jsonNode.get("create_time").asLong())
                this.albumId = album.id
                this.checksum = jsonNode.get("sha1").asText()
                this.mimeType = Files.probeContentType(Path(recordingName.fileName)) ?: "application/octet-stream"
                this.title = recordingName.fileName.substringBeforeLast(".")
                this.size = jsonNode.get("size").asLong()
            }
        }
    }
}

data class AlbumSyncInfo(
    val albumId: Long,
    val totalImageCount: Long,
)

data class AllItemsPage(
    val syncTag: String,
    val lastPage: Boolean,
    val assets: List<Asset>,
)

data class GlobalAllItemsPage(
    val syncTag: String,
    val lastPage: Boolean,
    val latestTagByGroupId: Map<String, Long?>,
    val assets: List<Asset>,
)

internal fun shouldFetchNextAssetPage(
    audioAlbum: Boolean,
    assetCount: Int,
    pageSize: Int,
    isLastPage: Boolean,
): Boolean =
    if (audioAlbum) assetCount == pageSize
    else assetCount > 0 && !isLastPage

private val XIAOMI_RECORDING_NAME_REGEX = Regex("""^(.+)\.([^._]+)_(\d+)_(\d+)_(\d+)_(\d+)$""")

internal data class XiaomiRecordingName(
    val fileName: String,
    val recordingType: RecordingType,
)

internal fun parseXiaomiRecordingName(name: String): XiaomiRecordingName {
    val match = XIAOMI_RECORDING_NAME_REGEX.matchEntire(name)
    if (match == null) {
        // 名称不符合标准格式时，从右侧剥离四段尾缀，类型记为 UNKNOWN。
        return XiaomiRecordingName(
            fileName = name.substringBeforeLast("_").substringBeforeLast("_").substringBeforeLast("_")
                .substringBeforeLast("_"),
            recordingType = RecordingType.UNKNOWN,
        )
    }

    val (base, ext, _, typeCode) = match.destructured
    return XiaomiRecordingName(
        fileName = "$base.$ext",
        recordingType = RecordingType.fromCode(typeCode.toIntOrNull() ?: -1),
    )
}
