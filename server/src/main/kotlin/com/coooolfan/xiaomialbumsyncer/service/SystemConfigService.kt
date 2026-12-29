package com.coooolfan.xiaomialbumsyncer.service

import cn.dev33.satoken.stp.StpUtil
import com.coooolfan.xiaomialbumsyncer.config.TaskScheduler
import com.coooolfan.xiaomialbumsyncer.controller.LoginRequest
import com.coooolfan.xiaomialbumsyncer.exception.AuthenticationException
import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.model.dto.SystemConfigInit
import com.coooolfan.xiaomialbumsyncer.model.dto.SystemConfigNotifyConfigUpdate
import com.coooolfan.xiaomialbumsyncer.model.dto.SystemConfigPasswordUpdate
import com.coooolfan.xiaomialbumsyncer.utils.DataImporter
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.fetcher.Fetcher
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.TimeZone

@Managed
class SystemConfigService(
    private val sql: KSqlClient,
    private val dataImporter: DataImporter,
) {
    // 避免一下循环依赖
    @Inject
    private lateinit var taskScheduler: TaskScheduler

    @Inject($$"${solon.app.auth.force-allow-password-login:false}")
    private var forceAllowPasswordLogin: Boolean = false

    fun isForceAllowPasswordLogin(): Boolean = forceAllowPasswordLogin

    fun isInit(): Boolean {
        return sql.executeQuery(SystemConfig::class) {
            selectCount()
        }[0] > 0
    }

    fun initConfig(create: SystemConfigInit) {
        if (isInit()) throw IllegalStateException("System is already initialized")

        sql.saveCommand(SystemConfig {
            id = CONFIG_ID
            password = hashPwd(create.password)
            exifToolPath = "exiftool"
            assetsDateMapTimeZone = "Asia/Shanghai"
            notifyConfig = NotifyConfig(
                url = "",
                headers = emptyMap(),
                body = "",
                dailySummaryBody = null,
                dailySummaryCron = null,
                dailySummaryTimeZone = null,
                passTokenExpiredBody = null
            )
            starNoticeDismissed = false
            passwordLoginEnabled = true
            passkeyLoginEnabled = true
            oidcLoginEnabled = false
            oidcConfig = OidcConfig()
        }, SaveMode.INSERT_ONLY).execute()
    }

    /**
     * 宿主网关托管鉴权模式下自动确保默认 SystemConfig 存在（幂等）。
     * 旧版升级时已有记录则直接保留，不做破坏性修改。
     */
    fun ensureInitializedForGateway() {
        if (isInit()) return

        val randomBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val randomPassword = Base64.getEncoder().encodeToString(randomBytes)
        val defaultTimeZone = TimeZone.getDefault().id.takeIf { it.isNotBlank() } ?: "Asia/Shanghai"

        try {
            sql.saveCommand(SystemConfig {
                id = CONFIG_ID
                password = hashPwd(randomPassword)
                exifToolPath = "exiftool"
                assetsDateMapTimeZone = defaultTimeZone
                notifyConfig = NotifyConfig(
                    url = "",
                    headers = emptyMap(),
                    body = "",
                    dailySummaryBody = null,
                    dailySummaryCron = null,
                    dailySummaryTimeZone = null,
                    passTokenExpiredBody = null
                )
                starNoticeDismissed = false
                passwordLoginEnabled = false
                passkeyLoginEnabled = false
                oidcLoginEnabled = false
                oidcConfig = OidcConfig()
            }, SaveMode.INSERT_ONLY).execute()
        } catch (e: Exception) {
            if (!isInit()) throw e
        }
    }

    fun verifyPassword(password: String) {
        if (!isInit()) throw IllegalStateException("System is not initialized")

        val lng = sql.executeQuery(SystemConfig::class) {
            where(table.id eq CONFIG_ID)
            where(table.password eq hashPwd(password))
            selectCount()
        }[0]

        if (lng != 1L) throw AuthenticationException("Auth failed")
    }

    fun login(login: LoginRequest) {
        if (!isInit()) throw IllegalStateException("System is not initialized")

        val config = sql.findOneById(SystemConfig::class, CONFIG_ID)
        if (!config.passwordLoginEnabled && !forceAllowPasswordLogin) {
            throw BadRequestException("Password login is disabled")
        }

        verifyPassword(login.password)
        StpUtil.login(0)
    }

    fun updateConfig(update: SystemConfig) {
        sql.saveCommand(SystemConfig(update) {
            id = CONFIG_ID
        }, SaveMode.UPDATE_ONLY).execute()
    }

    fun updatePassword(update: SystemConfigPasswordUpdate) {
        if (!isInit()) throw IllegalStateException("System is not initialized")

        val rows = sql.executeUpdate(SystemConfig::class) {
            set(table.password, hashPwd(update.password))
            where(table.id eq CONFIG_ID)
            where(table.password eq hashPwd(update.oldPassword))
        }

        if (rows != 1) throw AuthenticationException("Auth failed")
    }


    private fun hashPwd(password: String): String {
        val unHashed = "djshfpiuwEGfiugeiugfpiugpiuiuf$password"
        val digest = MessageDigest.getInstance("SHA3-384")
        val hashBytes = digest.digest(unHashed.toByteArray(Charsets.UTF_8))
        return hashBytes.joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }
    }

    fun importFromV2Db() {

        // 避免新旧数据冲突与合并，只允许空库导入

        val existsRows = sql.executeQuery(Album::class) { selectCount() }[0] + //
                sql.executeQuery(Crontab::class) { selectCount() }[0] + //
                sql.executeQuery(Asset::class) { selectCount() }[0]

        if (existsRows > 0) {
            throw IllegalStateException("当前数据库非空，导入已中止")
        }

        dataImporter.exec()
    }

    fun getConfig(fetcher: Fetcher<SystemConfig>): SystemConfig {
        return sql.findById(fetcher, CONFIG_ID) ?: throw IllegalStateException("System is not initialized")
    }

    fun getNotifyConfig(): NotifyConfig {
        return sql.findOneById(SystemConfig::class, CONFIG_ID).notifyConfig
    }

    fun updateNotifyConfig(update: SystemConfigNotifyConfigUpdate) {
        sql.saveCommand(SystemConfig {
            id = CONFIG_ID
            notifyConfig = update.notifyConfig
        }, SaveMode.UPDATE_ONLY).execute()
        taskScheduler.initJobs()
    }

    fun dismissStarNotice() {
        sql.executeUpdate(SystemConfig::class) {
            set(table.starNoticeDismissed, true)
            where(table.id eq CONFIG_ID)
        }
    }

    companion object {
        const val CONFIG_ID = 0L
    }
}
