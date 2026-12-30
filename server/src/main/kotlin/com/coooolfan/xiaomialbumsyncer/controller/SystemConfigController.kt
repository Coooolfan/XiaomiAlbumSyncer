package com.coooolfan.xiaomialbumsyncer.controller

import cn.dev33.satoken.annotation.SaCheckLogin
import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.model.NotifyConfig
import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import com.coooolfan.xiaomialbumsyncer.platform.fnos.FnosOpenApiClient
import com.coooolfan.xiaomialbumsyncer.model.SystemConfig
import com.coooolfan.xiaomialbumsyncer.model.by
import com.coooolfan.xiaomialbumsyncer.model.dto.SystemConfigInit
import com.coooolfan.xiaomialbumsyncer.model.dto.SystemConfigNotifyConfigUpdate
import com.coooolfan.xiaomialbumsyncer.model.dto.SystemConfigPasswordUpdate
import com.coooolfan.xiaomialbumsyncer.model.dto.SystemConfigUpdate
import com.coooolfan.xiaomialbumsyncer.service.DebugService
import com.coooolfan.xiaomialbumsyncer.service.MountPathService
import com.coooolfan.xiaomialbumsyncer.service.SystemConfigService
import org.babyfish.jimmer.client.FetchBy
import org.babyfish.jimmer.client.meta.Api
import org.babyfish.jimmer.sql.kt.fetcher.newFetcher
import org.noear.solon.annotation.Body
import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.core.handle.MethodType
import org.noear.solon.core.runtime.NativeDetector.inNativeImage
import org.noear.solon.core.runtime.NativeDetector.isAotRuntime


/**
 * 系统配置管理控制器
 *
 * 提供系统配置相关的API接口，包括系统初始化、配置更新、密码管理、系统信息查询等功能
 * 部分接口需要用户登录认证（通过方法级别注解 @SaCheckLogin 控制）
 *
 * @property service 系统配置服务，用于处理系统配置相关的业务逻辑
 * @property debugService 调试服务，用于获取系统调试信息
 */
@Api
@Controller
@Mapping("/api/system-config")
class SystemConfigController(
    private val service: SystemConfigService,
    private val debugService: DebugService,
    private val mountPathService: MountPathService,
    private val runtimeConfig: AppRuntimeConfig,
    private val fnosOpenApiClient: FnosOpenApiClient,
) {

    /**
     * 检查系统是否已完成初始化
     *
     * 此接口用于检查系统配置是否已经完成初始化设置
     * 无需登录认证即可访问（公开接口）
     *
     * @return IsInitResponse 返回初始化状态，包含布尔值表示是否已初始化
     *
     * @api GET /api/system-config
     * @permission 公开接口，无需认证
     * @description 调用SystemConfigService.isInit()方法检查系统初始化状态
     */
    @Api
    @Mapping(method = [MethodType.GET])
    fun isInit(): IsInitResponse {
        return IsInitResponse(service.isInit())
    }

    /**
     * 初始化系统配置
     *
     * 此接口用于首次设置系统的基本配置信息
     * 无需登录认证即可访问（公开接口）
     *
     * @param create 系统配置初始化参数，包含初始配置信息
     *
     * @api POST /api/system-config
     * @permission 公开接口，无需认证
     * @description 调用SystemConfigService.initConfig()方法初始化系统配置
     */
    @Api
    @Mapping(method = [MethodType.POST])
    fun initConfig(@Body create: SystemConfigInit) {
        return service.initConfig(create)
    }

    /**
     * 更新普通系统配置
     *
     * 此接口用于更新系统的普通配置信息（如exif工具路径等）
     * 需要用户登录认证才能访问
     *
     * @param update 系统配置更新参数，包含新的配置信息
     *
     * @api POST /api/system-config/normal
     * @permission 需要登录认证
     * @description 调用SystemConfigService.updateConfig()方法更新普通系统配置
     */
    @Api
    @Mapping("/normal", method = [MethodType.POST])
    @SaCheckLogin
    fun updateSystemConfig(@Body update: SystemConfigUpdate) {
        return service.updateConfig(update.toEntity())
    }

    /**
     * 获取普通系统配置
     *
     * 此接口用于获取系统的普通配置信息（如exif工具路径等）
     * 需要用户登录认证才能访问
     *
     * @return SystemConfig 返回系统的普通配置信息
     *
     * @api GET /api/system-config/normal
     * @permission 需要登录认证
     * @description 调用SystemConfigService.getConfig()方法获取普通系统配置
     */
    @Api
    @Mapping("/normal", method = [MethodType.GET])
    @SaCheckLogin
    fun getSystemConfig(): @FetchBy("NORMAL_SYSTEM_CONFIG") SystemConfig {
        return service.getConfig(NORMAL_SYSTEM_CONFIG)
    }


    /**
     * 更新用户密码
     *
     * 此接口用于更新系统的用户登录密码
     * 需要用户登录认证才能访问
     *
     * @param update 密码更新参数，包含新的密码信息
     *
     * @api POST /api/system-config/password
     * @permission 需要登录认证
     * @description 调用SystemConfigService.updatePassword()方法更新用户密码
     */
    @Api
    @Mapping("/password", method = [MethodType.POST])
    @SaCheckLogin
    fun updatePassword(
        @Body update: SystemConfigPasswordUpdate
    ) {
        return service.updatePassword(update)
    }


    /**
     * 获取系统信息
     *
     * 此接口用于获取当前系统的运行时信息，包括JVM版本、AOT运行时状态等
     * 需要用户登录认证才能访问
     *
     * @return SystemInfoResponse 返回系统信息响应，包含AOT运行时、原生镜像、JVM版本等信息
     *
     * @api GET /api/system-config/info
     * @permission 需要登录认证
     * @description 从系统属性和运行时检测器中获取系统信息
     */
    @Api
    @Mapping("/info", method = [MethodType.GET])
    @SaCheckLogin
    fun getSystemInfo(): SystemInfoResponse {
        val jvmVersion = System.getProperty("java.version")
        val isAotRuntime = isAotRuntime()
        val isNativeImage = inNativeImage()
        val liveSharedFolders = if (runtimeConfig.isFnos) {
            fnosOpenApiClient.getSharedAccessibleFolders()
        } else {
            null
        }
        return SystemInfoResponse(
            aotRuntime = isAotRuntime,
            nativeImage = isNativeImage,
            jvmVersion = jvmVersion,
            defaultDownloadPath = mountPathService.resolveDefaultDownloadPath(liveSharedFolders = liveSharedFolders),
            platform = runtimeConfig.platform.wireValue,
            gatewayAuth = runtimeConfig.isGatewayAuth,
        )
    }

    /**
     * 获取系统调试信息
     *
     * 此接口用于获取系统的详细调试信息，用于问题诊断和系统监控
     * 需要用户登录认证才能访问
     *
     * @return String 返回系统调试信息字符串
     *
     * @api GET /api/system-config/info/debug
     * @permission 需要登录认证
     * @description 调用DebugService.getDebugInfo()方法获取系统调试信息
     */
    @Api
    @Mapping("/info/debug", method = [MethodType.GET])
    @SaCheckLogin
    fun getSystemDebugInfo(): String {
        return debugService.getDebugInfo()
    }

    /**
     * 检查路径是否为挂载点
     *
     * 此接口用于判断传入绝对路径是否为明确挂载点
     * 非 Docker 运行环境固定返回 false
     * 需要用户登录认证才能访问
     *
     * @param request 路径检查请求，包含待检查的绝对路径
     * @return MountPathCheckResponse 挂载点检查结果
     *
     * @api POST /api/system-config/mount-path
     * @permission 需要登录认证
     */
    @Api
    @Mapping("/mount-path", method = [MethodType.POST])
    @SaCheckLogin
    fun checkMountPath(@Body request: MountPathCheckRequest): MountPathCheckResponse {
        val mounted = mountPathService.checkExplicitMountPoint(request.path)
        val inDocker = mountPathService.isRunningInDockerContainer()
        return MountPathCheckResponse(
            mounted = mounted,
            inDocker = inDocker
        )
    }

    /**
     * 从旧版本数据库导入数据
     *
     * 此接口用于从旧版本的数据库中导入数据到当前系统
     * 需要用户登录认证才能访问
     *
     * @api POST /api/system-config/import-from-v2
     * @permission 需要登录认证
     * @description 调用SystemConfigService.importFromV2Db()方法执行数据导入操作
     */
    @Api
    @Mapping("/import-from-v2", method = [MethodType.POST])
    @SaCheckLogin
    fun importFromV2Db() {
        return service.importFromV2Db()
    }

    /**
     * 获取通知配置
     *
     * 此接口用于获取系统当前的通知配置（URL、请求头、请求体模板）
     * 需要用户登录认证才能访问
     *
     * @return NotifyConfig 返回当前通知配置
     *
     * @api GET /api/system-config/notify-config
     * @permission 需要登录认证
     * @description 调用SystemConfigService.getNotifyConfig()方法获取通知配置
     */
    @Api
    @Mapping("/notify-config", method = [MethodType.GET])
    @SaCheckLogin
    fun getNotifyConfig(): NotifyConfig {
        return service.getNotifyConfig()
    }

    /**
     * 更新通知配置
     *
     * 此接口用于更新系统通知配置（URL、请求头、请求体模板）
     * 需要用户登录认证才能访问
     *
     * @param update 通知配置更新参数
     *
     * @api POST /api/system-config/notify-config
     * @permission 需要登录认证
     * @description 调用SystemConfigService.updateNotifyConfig()方法更新通知配置
     */
    @Api
    @Mapping("/notify-config", method = [MethodType.POST])
    @SaCheckLogin
    fun updateNotifyConfig(
        @Body update: SystemConfigNotifyConfigUpdate
    ) {
        service.updateNotifyConfig(update)
    }

    /**
     * 关闭 Star 提示卡片
     *
     * 此接口用于将 Star 提示卡片标记为已关闭，标记后不再展示
     * 需要用户登录认证才能访问
     *
     * @api POST /api/system-config/star-notice/dismiss
     * @permission 需要登录认证
     * @description 调用SystemConfigService.dismissStarNotice()方法更新标记
     */
    @Api
    @Mapping("/star-notice/dismiss", method = [MethodType.POST])
    @SaCheckLogin
    fun dismissStarNotice() {
        service.dismissStarNotice()
    }

    companion object {
        val NORMAL_SYSTEM_CONFIG = newFetcher(SystemConfig::class).by {
            exifToolPath()
            starNoticeDismissed()
        }
    }
}

/**
 * 系统初始化状态响应数据类
 *
 * @property init 系统是否已完成初始化
 */
data class IsInitResponse(
    val init: Boolean
)

/**
 * 系统信息响应数据类
 *
 * @property aotRuntime 是否运行在AOT运行时
 * @property nativeImage 是否运行在原生镜像中
 * @property jvmVersion JVM版本号
 * @property appVersion 应用程序版本号
 * @property defaultDownloadPath 默认下载路径
 */
data class SystemInfoResponse(
    val aotRuntime: Boolean,
    val nativeImage: Boolean,
    val jvmVersion: String?,
    val appVersion: String = loadAppVersion(),
    val defaultDownloadPath: String = MountPathService.DEFAULT_DOWNLOAD_PATH,
    val platform: String = AppPlatform.STANDALONE.wireValue,
    val gatewayAuth: Boolean = false,
)

data class MountPathCheckRequest(
    val path: String
)

data class MountPathCheckResponse(
    val mounted: Boolean,
    val inDocker: Boolean
)

/**
 * 加载应用程序版本号
 *
 * 从版本属性文件中读取应用程序版本号，如果读取失败则返回 "dev"
 *
 * @return 应用程序版本号字符串
 */
private fun loadAppVersion(): String {
    return try {
        val props = java.util.Properties()
        SystemInfoResponse::class.java.classLoader
            .getResourceAsStream("version.properties")
            ?.use { props.load(it) }
        props.getProperty("app.version", "dev")
    } catch (_: Exception) {
        "dev"
    }
}
