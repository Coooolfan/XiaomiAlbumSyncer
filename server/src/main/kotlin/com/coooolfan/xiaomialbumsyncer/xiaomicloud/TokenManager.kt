package com.coooolfan.xiaomialbumsyncer.xiaomicloud


import com.coooolfan.xiaomialbumsyncer.config.XiaomiApiProperties
import com.coooolfan.xiaomialbumsyncer.model.ProviderAccount
import com.coooolfan.xiaomialbumsyncer.model.credentials
import com.coooolfan.xiaomialbumsyncer.model.dto.generateXiaomiDeviceId
import com.coooolfan.xiaomialbumsyncer.model.dto.readXiaomiDeviceId
import com.coooolfan.xiaomialbumsyncer.model.dto.readXiaomiPassToken
import com.coooolfan.xiaomialbumsyncer.model.dto.writeXiaomiCredentials
import com.coooolfan.xiaomialbumsyncer.model.id
import com.coooolfan.xiaomialbumsyncer.service.NotifyService
import com.coooolfan.xiaomialbumsyncer.utils.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.Request
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.Solon
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.*
import java.util.concurrent.ConcurrentHashMap

data class MiPushAuth(
    val userId: String,
    val serviceToken: String,
    val ssecurity: String,
    val deviceId: String,
)

class PassTokenExpiredException(message: String) : RuntimeException(message)

@Managed
class TokenManager(private val sql: KSqlClient, private val notifyService: NotifyService) {

    @Inject
    private lateinit var apiProperties: XiaomiApiProperties

    private val log = org.slf4j.LoggerFactory.getLogger(TokenManager::class.java)

    private val tokenCache = ConcurrentHashMap<Long, CachedToken>()
    private val pushAuthCache = ConcurrentHashMap<Long, CachedPushAuth>()

    // passToken 失效告警为一次性事件，避免每次定时任务失败都重复推送
    private val passTokenAlerted = ConcurrentHashMap.newKeySet<Long>()

    data class CachedToken(
        val serviceToken: String,
        val userId: String,
        val lastFreshenTime: Instant
    )

    private data class CachedPushAuth(
        val auth: MiPushAuth,
        val lastFreshenTime: Instant,
    )

    fun getAuthPair(accountId: Long): Pair<String, String> {
        val cached = tokenCache[accountId]
        if (cached != null && !needRefresh(cached.lastFreshenTime)) {
            return cached.userId to cached.serviceToken
        }

        synchronized(this) {
            // 双重检查
            val cachedAgain = tokenCache[accountId]
            if (cachedAgain != null && !needRefresh(cachedAgain.lastFreshenTime)) {
                return cachedAgain.userId to cachedAgain.serviceToken
            }

            log.info("账号 {} 的 Service token 已过期或不存在，重新获取中...", accountId)

            val account = sql.findById(ProviderAccount::class, accountId)
                ?: throw IllegalStateException("Account not found: $accountId")

            val serviceToken = genServiceToken(account)
            passTokenAlerted.remove(accountId)
            tokenCache[accountId] = CachedToken(serviceToken, account.userId, Instant.now())

            return account.userId to serviceToken
        }
    }

    fun invalidateToken(accountId: Long) {
        tokenCache.remove(accountId)
        pushAuthCache.remove(accountId)
        passTokenAlerted.remove(accountId)
        log.info("账号 {} 的 token 缓存已清除", accountId)
    }

    /**
     * 获取 MiPush 长连接所需的 micloud 会话凭据（serviceToken + ssecurity + 稳定 deviceId）。
     * 复用账号已保存的 userId 与 passToken，通过 Passport serviceLogin(sid=micloud) 换取。
     */
    fun getMiPushAuth(accountId: Long, forceRefresh: Boolean = false): MiPushAuth {
        if (!forceRefresh) {
            val cached = pushAuthCache[accountId]
            if (cached != null && !needRefresh(cached.lastFreshenTime)) {
                return cached.auth
            }
        }

        synchronized(this) {
            if (!forceRefresh) {
                val cachedAgain = pushAuthCache[accountId]
                if (cachedAgain != null && !needRefresh(cachedAgain.lastFreshenTime)) {
                    return cachedAgain.auth
                }
            }

            val account = sql.findById(ProviderAccount::class, accountId)
                ?: throw IllegalStateException("Account not found: $accountId")

            val auth = genMiPushAuth(account)
            passTokenAlerted.remove(accountId)
            pushAuthCache[accountId] = CachedPushAuth(auth, Instant.now())
            return auth
        }
    }

    private fun needRefresh(lastFreshenTime: Instant): Boolean {
        // serviceToken 的过期时间非常短，10 分钟强制刷新
        return Instant.now().isAfter(lastFreshenTime.plusSeconds(60 * 10))
    }

    private fun genServiceToken(account: ProviderAccount): String {

        val (passToken, deviceId) = resolveXiaomiCredentials(account)
        val userId = account.userId

        // 步骤一 ：获取 loginUrl
        val followUp = URLEncoder.encode(apiProperties.baseUrl.toString(), StandardCharsets.UTF_8)
        val preLoginReq = Request.Builder().url(
            apiProperties.url("api/user/login?ts=${System.currentTimeMillis()}&followUp=$followUp&_locale=zh_CN")
        ).ua()
            .header("Cookie", withCookie("userId" to userId, "deviceId" to deviceId, "passToken" to passToken)).get()
            .build()
        val loginUrl = client().newCall(preLoginReq).execute().use { res ->
            throwIfNotSuccess(res.code)
            Solon.context().objectMapper.readTree(res.body)
        }.at("/data/loginUrl").asText()

        // 步骤二：向 loginUrl 发起请求，获取 签名参数
        val loginReq = Request.Builder().url(loginUrl).ua()
            .header("Cookie", withCookie("userId" to userId, "deviceId" to deviceId, "passToken" to passToken)).get()
            .build()
        val (location, loginResMeta) = client().newCall(loginReq).execute().use { res ->
            val code = res.code
            val headers = res.headers.toString()
            val body = res.body.string()
            throwIfNotSuccess(code)
            res.header("Location") to Triple(code, headers, body)
        }
        val (loginResCode, loginResHeaders, loginResDebugBody) = loginResMeta

        if (location == null) {
            log.error("loginResStatusCode: $loginResCode body: $loginResDebugBody headers: $loginResHeaders")
            error("no Location header")
        }

        // 步骤三：获取 serviceToken
        val tokenReq = Request.Builder().url(location).ua()
            .header("Cookie", withCookie("userId" to userId, "deviceId" to deviceId, "passToken" to passToken)).get()
            .build()
        val setCookies = client().newCall(tokenReq).execute().use { res ->
            throwIfNotSuccess(res.code)
            res.headers("Set-Cookie")
        }

        log.info("cookiesSize: ${setCookies.size}")

        val serviceToken = setCookies.firstOrNull { it.startsWith("serviceToken=") }?.substringAfter("serviceToken=")
            ?.substringBefore(";")

        // passToken 失效的特征：响应的 Set-Cookie 不再下发 serviceToken
        if (serviceToken == null) {
            onPassTokenInvalid(account)
            error("no serviceToken from remote")
        }

        log.info("serviceToken 获取成功")

        return serviceToken

    }

    private fun genMiPushAuth(account: ProviderAccount): MiPushAuth {
        val (passToken, deviceId) = resolveXiaomiCredentials(account)
        val userId = account.userId
        val uDevId = sha1Base64("$userId$deviceId")

        val step1Req = Request.Builder()
            .url(apiProperties.passportUrl(PASSPORT_MICLOUD_LOGIN_PATH))
            .ua()
            .header(
                "Cookie",
                withCookie(
                    "userId" to userId,
                    "passToken" to passToken,
                    "deviceId" to deviceId,
                    "uDevId" to uDevId,
                )
            )
            .get()
            .build()

        val rawBody = client().newCall(step1Req).execute().use { res ->
            throwIfNotSuccess(res.code)
            res.body.string()
        }.removePrefix(PASSPORT_JSON_PREFIX)

        val json = Solon.context().objectMapper.readTree(rawBody)
        val code = json.path("code").asInt(-1)
        if (code == PASSPORT_AUTH_FAILED_CODE) {
            onPassTokenInvalid(account)
            throw PassTokenExpiredException("账号 ${account.id} 的 passToken 已失效 (code=$code)")
        }
        val location = json.path("location").asText("")
        val ssecurity = json.path("ssecurity").asText("")
        val nonce = NONCE_REGEX.find(rawBody)?.groupValues?.get(1) ?: json.path("nonce").asText("")
        if (code != 0 || location.isBlank() || ssecurity.isBlank() || nonce.isBlank()) {
            error("获取 micloud 登录票据失败: code=$code, desc=${json.path("desc").asText("")}")
        }

        val clientSign = sha1Base64("nonce=$nonce&$ssecurity")
        val step2Url = "$location&clientSign=${URLEncoder.encode(clientSign, StandardCharsets.UTF_8)}"
        val step2Req = Request.Builder().url(step2Url).ua().get().build()
        val setCookies = client().newCall(step2Req).execute().use { res ->
            throwIfNotSuccess(res.code)
            res.headers("Set-Cookie")
        }

        val serviceToken = setCookies.firstNotNullOfOrNull { header ->
            val kv = header.substringBefore(";").trim()
            val eq = kv.indexOf('=')
            if (eq <= 0) return@firstNotNullOfOrNull null
            val name = kv.substring(0, eq).trim()
            if (name == "serviceToken" || name == "micloud_serviceToken") {
                kv.substring(eq + 1).trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }

        if (serviceToken == null) {
            onPassTokenInvalid(account)
            throw PassTokenExpiredException("获取 micloud serviceToken 失败，未返回有效 Cookie")
        }

        log.info("账号 {} 的 MiPush 认证凭据获取成功", account.id)

        return MiPushAuth(
            userId = userId,
            serviceToken = serviceToken,
            ssecurity = ssecurity,
            deviceId = deviceId,
        )
    }

    /**
     * 读取账号的 passToken 与持久化 deviceId；存量账号尚未记录 deviceId 时补生成并写回数据库。
     */
    private fun resolveXiaomiCredentials(account: ProviderAccount): Pair<String, String> {
        val passToken = readXiaomiPassToken(account.credentials)
        val existingDeviceId = readXiaomiDeviceId(account.credentials)
        if (existingDeviceId != null) {
            return passToken to existingDeviceId
        }
        val newDeviceId = generateXiaomiDeviceId()
        sql.executeUpdate(ProviderAccount::class) {
            set(table.credentials, writeXiaomiCredentials(passToken, newDeviceId))
            where(table.id eq account.id)
        }
        log.info("已为存量小米账号 {} 补齐持久化 deviceId", account.id)
        return passToken to newDeviceId
    }

    private fun onPassTokenInvalid(account: ProviderAccount) {
        if (!passTokenAlerted.add(account.id)) return
        log.error("账号 {}({}) 的 passToken 已失效，请在设置中更新", account.id, account.userId)
        CoroutineScope(Dispatchers.IO).launch {
            notifyService.sendPassTokenExpired(account)
        }
    }

    companion object {
        private const val PASSPORT_MICLOUD_LOGIN_PATH =
            "pass/serviceLogin?_locale=zh_CN&_snsNone=true&sid=micloud&_json=true"
        private const val PASSPORT_JSON_PREFIX = "&&&START&&&"
        private const val PASSPORT_AUTH_FAILED_CODE = 70016
        private val NONCE_REGEX = Regex(""""nonce"\s*:\s*(\d+)""")

        internal fun sha1Base64(input: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(StandardCharsets.UTF_8))
            return Base64.getEncoder().encodeToString(digest)
        }
    }

}
