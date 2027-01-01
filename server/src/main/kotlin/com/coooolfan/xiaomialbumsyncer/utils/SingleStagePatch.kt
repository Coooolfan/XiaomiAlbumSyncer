package com.coooolfan.xiaomialbumsyncer.utils

import com.coooolfan.xiaomialbumsyncer.model.Asset
import com.coooolfan.xiaomialbumsyncer.model.SystemConfig
import com.coooolfan.xiaomialbumsyncer.platform.ugos.UgosStorage
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.*
import kotlin.io.path.Path

@Managed
class SingleStagePatch(private val storage: UgosStorage) {

    private val log = LoggerFactory.getLogger(SingleStagePatch::class.java)

    fun fillExifTime(
        assetPathMap: Map<Asset, Path>,
        systemConfig: SystemConfig,
        timeZone: TimeZone
    ) {
        val config = ExifRewriteConfig(Path(systemConfig.exifToolPath), timeZone)
        forEachAsset(
            assetPathMap = assetPathMap,
            startLabel = "填充下载文件的 EXIF 时间",
            progressLabel = "填充第 %d 个文件的 Exif 数据",
            errorMessage = { asset, _ -> "修改文件 EXIF 时间失败，跳过此文件，Asset ID: ${asset.id}" },
        ) { asset, path ->
            rewriteExifTime(asset, path, config)
        }
    }

    fun rewriteFileSystemTime(assetPathMap: Map<Asset, Path>) {
        forEachAsset(
            assetPathMap = assetPathMap,
            startLabel = "重写下载文件的文件系统时间",
            progressLabel = "重写第 %d 个文件的文件系统时间",
            errorMessage = { asset, path ->
                "修改文件系统时间未能正确返回，此操作的结果不可知，Asset ID: ${asset.id}，Asset Path: $path"
            },
        ) { asset, path ->
            rewriteFSTime(path, asset.dateTaken)
        }
    }

    private fun forEachAsset(
        assetPathMap: Map<Asset, Path>,
        startLabel: String,
        progressLabel: String,
        errorMessage: (Asset, Path) -> String,
        action: (Asset, Path) -> Unit,
    ) {
        log.info("开始{}，共 {} 个文件需要处理", startLabel, assetPathMap.size)
        val step = maxOf(assetPathMap.size / 10, 1)
        assetPathMap.entries.forEachIndexed { i, (asset, path) ->
            if ((i + 1) % step == 0) {
                log.info("正在尝试{}，总进度：{}", progressLabel.format(i + 1), (i + 1).percentOf(assetPathMap.size))
            }
            try {
                // 排队期间授权和历史文件都可能发生变化。
                storage.validateFile(path)
                if (!storage.isUgos || Files.isRegularFile(path, NOFOLLOW_LINKS)) action(asset, path)
            } catch (e: Exception) {
                log.error(errorMessage(asset, path))
                e.printStackTrace()
            }
        }
    }

}