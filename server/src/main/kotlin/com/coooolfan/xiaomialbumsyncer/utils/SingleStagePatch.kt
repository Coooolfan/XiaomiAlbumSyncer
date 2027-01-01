package com.coooolfan.xiaomialbumsyncer.utils

import com.coooolfan.xiaomialbumsyncer.model.Asset
import com.coooolfan.xiaomialbumsyncer.model.SystemConfig
import com.coooolfan.xiaomialbumsyncer.platform.ugos.UgosStorage
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.*
import kotlin.io.path.Path

@Managed
class SingleStagePatch(private val storage: UgosStorage) {

    private val log = LoggerFactory.getLogger(SingleStagePatch::class.java)

    fun fillExifTime(
        assetsByPath: Map<Path, Asset>,
        systemConfig: SystemConfig,
        timeZone: TimeZone
    ) {
        val config = ExifRewriteConfig(Path(systemConfig.exifToolPath), timeZone)
        forEachAsset(
            assetsByPath = assetsByPath,
            startLabel = "填充下载文件的 EXIF 时间",
            progressLabel = "填充第 %d 个文件的 Exif 数据",
            errorMessage = { asset, _ -> "修改文件 EXIF 时间失败，跳过此文件，Asset ID: ${asset.id}" },
        ) { asset, path ->
            rewriteExifTime(asset, path, config)
        }
    }

    fun rewriteFileSystemTime(assetsByPath: Map<Path, Asset>) {
        forEachAsset(
            assetsByPath = assetsByPath,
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
        assetsByPath: Map<Path, Asset>,
        startLabel: String,
        progressLabel: String,
        errorMessage: (Asset, Path) -> String,
        action: (Asset, Path) -> Unit,
    ) {
        log.info("开始{}，共 {} 个文件需要处理", startLabel, assetsByPath.size)
        val step = maxOf(assetsByPath.size / 10, 1)
        assetsByPath.entries.forEachIndexed { i, (path, asset) ->
            if ((i + 1) % step == 0) {
                log.info("正在尝试{}，总进度：{}", progressLabel.format(i + 1), (i + 1).percentOf(assetsByPath.size))
            }
            try {
                // 排队期间目录授权和文件都可能变化。
                storage.validate(path.toString())
                if (Files.isRegularFile(path)) action(asset, path)
            } catch (e: Exception) {
                log.error("{}，{}", errorMessage(asset, path), stageFailure(startLabel, e))
            }
        }
    }

}