package com.coooolfan.xiaomialbumsyncer.e2e

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Comparator

class ApiE2eSuite {

    private val mcpJson = ObjectMapper()

    @Test
    fun fullApiWorkflow() {
        val workDir = Files.createTempDirectory("xiaomi-api-e2e-")
        try {
            MockXiaomiApiServer.start(enablePush = true).use { mock ->
                val icloudAccountId = ApplicationProcess.start(
                    mock.baseUrl,
                    workDir,
                    extraEnvironment = mock.pushEnvironment(),
                ).use { application ->
                    try {
                        executeWorkflow(application.api, mock, workDir)
                    } catch (e: Throwable) {
                        throw AssertionError("API E2E 执行失败: ${e.message}\n\n应用日志:\n${application.logs()}", e)
                    }
                }
                ApplicationProcess.start(mock.baseUrl, workDir).use { restored ->
                    try {
                        restoreICloudSession(restored.api, mock, icloudAccountId)
                    } catch (e: Throwable) {
                        throw AssertionError("iCloud 会话恢复失败: ${e.message}\n\n应用日志:\n${restored.logs()}", e)
                    }
                }
                mock.assertNoUnexpectedRequests()
            }
        } finally {
            deleteRecursively(workDir)
        }
    }

    private fun executeWorkflow(api: ApiClient, mock: MockXiaomiApiServer, workDir: Path): Long {
        assertFalse(api.json(api.get("/api/system-config").expect(200)).path("init").asBoolean())
        api.post("/api/system-config", mapOf("password" to "e2e-password")).expect(200)
        api.get("/api/token?password=${api.encode("wrong-password")}").expect(401)
        api.get("/api/token?password=${api.encode("e2e-password")}").expect(200)

        assertTrue(api.json(api.get("/api/system-config").expect(200)).path("init").asBoolean())
        api.get("/api/system-config/normal").expect(200)
        api.post("/api/system-config/normal", mapOf("exifToolPath" to "exiftool")).expect(200)
        api.get("/api/system-config/info").expect(200)
        api.get("/api/system-config/info/debug").expect(200)
        api.post("/api/system-config/mount-path", mapOf("path" to workDir.toString())).expect(200)
        api.get("/api/system-config/notify-config").expect(200)
        api.post(
            "/api/system-config/notify-config",
            mapOf(
                "notifyConfig" to linkedMapOf<String, Any?>(
                    "url" to "${mock.baseUrl}/_control/v1/notify",
                    "headers" to mapOf("Content-Type" to "application/json"),
                    "body" to "{\"text\":\"${'$'}{crontab.name}\",\"success\":\"${'$'}{success}/${'$'}{total}\"}",
                    "dailySummaryBody" to null,
                    "dailySummaryCron" to null,
                    "dailySummaryTimeZone" to null,
                )
            )
        ).expect(200)

        api.get("/api/openapi.yml").expect(200)
        api.get("/api/openapi.zip").expect(200)
        api.get("/api/openapi.html").expect(200)

        api.get("/api/passkey/available").expect(200)
        api.get("/api/passkey").expect(200)
        val registerStart = api.post(
            "/api/passkey/register/start",
            mapOf("password" to "e2e-password", "credentialName" to "e2e-passkey")
        ).expect(200)
        assertTrue(api.json(registerStart).path("challenge").asText().isNotBlank())
        api.post("/api/passkey/authenticate/start").expect(500)

        val account = api.json(
            api.post(
                "/api/account",
                mapOf(
                    "nickname" to "Mock Xiaomi",
                    "passToken" to "mock-pass-token",
                    "userId" to "mock-user",
                )
            ).expect(200)
        )
        assertFalse(account.has("credentials"))
        assertFalse(account.has("passToken"))
        assertEquals("UNVERIFIED", account.path("authState").asText())
        val accountId = account.path("id").asLong()
        val accountList = api.json(api.get("/api/account").expect(200))
        assertFalse(accountList.toString().contains("mock-pass-token"))
        assertFalse(accountList.toString().contains("credentials"))
        val updatedXiaomi = api.json(
            api.put(
                "/api/account/$accountId",
                mapOf(
                    "nickname" to "Mock Xiaomi Updated",
                    "userId" to "mock-user",
                )
            ).expect(200)
        )
        assertEquals("Mock Xiaomi Updated", updatedXiaomi.path("nickname").asText())

        val e2eeStatus = api.json(api.get("/api/xiaomi/e2ee/$accountId/status").expect(200))
        assertEquals("DISABLED", e2eeStatus.path("state").asText())
        assertEquals(0, e2eeStatus.path("cachedKeyCount").asInt())
        assertFalse(e2eeStatus.has("credentials"))
        api.post("/api/xiaomi/e2ee/$accountId/verify", mapOf("code" to "12345")).expect(400)
        val verifyDisabled = api.json(api.post("/api/xiaomi/e2ee/$accountId/verify", mapOf("code" to "123456")).expect(400))
        assertTrue(verifyDisabled.path("description").asText().contains("未开启高级数据保护"))
        api.post("/api/xiaomi/e2ee/$accountId/captcha").expect(400)

        val albums = api.json(api.get("/api/album/latest/$accountId").expect(200))
        assertEquals(3, albums.size())
        val refreshedAccounts = api.json(api.get("/api/account").expect(200))
        assertEquals(
            "READY",
            refreshedAccounts.first { it.path("id").asLong() == accountId }.path("authState").asText(),
        )
        val cameraAlbumId = findAlbumId(albums, "1")
        val screenshotsAlbumId = findAlbumId(albums, "2")
        val audioAlbumId = findAlbumId(albums, "-1")
        api.get("/api/album").expect(200)

        val cameraAssets = api.json(api.get("/api/asset/$cameraAlbumId/latest").expect(200))
        assertEquals(mock.mediaSha1, cameraAssets.first().path("checksum").asText())
        api.get("/api/asset/$cameraAlbumId").expect(200)
        val audioAssets = api.json(api.get("/api/asset/$audioAlbumId/latest").expect(200))
        assertEquals("sample-audio.m4a", audioAssets.first().path("fileName").asText())
        api.get("/api/album/date-map?albumIds=$cameraAlbumId").expect(200)

        val downloadDir = workDir.resolve("downloads")
        val config = linkedMapOf<String, Any?>(
            "expression" to "0 0 0 1 1 ? 2099",
            "timeZone" to "UTC",
            "targetPath" to downloadDir.toString(),
            "downloadImages" to true,
            "downloadVideos" to false,
            "rewriteExifTime" to false,
            "rewriteExifTimeZone" to "UTC",
            "skipExistingFile" to false,
            "rewriteFileSystemTime" to false,
            "checkSha1" to true,
            "fetchFromDbSize" to 2,
            "downloaders" to 1,
            "verifiers" to 1,
            "exifProcessors" to 1,
            "fileTimeWorkers" to 1,
            "downloadAudios" to false,
            "notify" to true,
        )
        val crontabBody = linkedMapOf<String, Any?>(
            "name" to "API E2E",
            "description" to "Native metadata coverage",
            "enabled" to false,
            "syncMode" to "FULL",
            "config" to config,
            "accountId" to accountId,
            "albumIds" to listOf(cameraAlbumId),
        )
        val crontab = api.json(api.post("/api/crontab", crontabBody).expect(200))
        val crontabId = crontab.path("id").asLong()
        api.put("/api/crontab/$crontabId", mapOf("description" to "Native metadata E2E")).expect(200)
        api.get("/api/crontab").expect(200)
        api.post("/api/crontab/$crontabId/current").expect(200)
        api.post("/api/crontab/$crontabId/executions").expect(200)

        val historyId = awaitCompletedHistory(api, crontabId)
        val detailPage = api.json(
            api.get("/api/crontab/history/$historyId/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(1, detailPage.path("totalRowCount").asInt())
        val detail = detailPage.path("rows").first()
        assertTrue(detail.path("downloadCompleted").asBoolean())
        assertTrue(detail.path("sha1Verified").asBoolean())
        assertTrue(detail.path("exifFilled").asBoolean())
        assertTrue(detail.path("fsTimeUpdated").asBoolean())
        assertTrue(detail.path("message").isMissingNode || detail.path("message").isNull)

        val downloadedFile = Path.of(detail.path("filePath").asText())
        assertTrue(Files.isRegularFile(downloadedFile), "下载文件不存在: $downloadedFile")
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(downloadedFile))
        mock.awaitRequest("/_control/v1/notify", Duration.ofSeconds(10))

        assertEquals(1, mock.routeCount("/gallery/user/album/list"))
        assertTrue(mock.routeCount("/gallery/user/galleries") >= 2)
        assertEquals(0, mock.routeCount("/gallery/user/timeline"))
        assertTrue(mock.routeCount("/gallery/image/storage") >= 1)
        assertTrue(mock.routeCount("/mock/oss/101") >= 1)
        assertTrue(mock.routeCount("/mock/download/101") >= 1)

        executeMcpWorkflow(api, crontabId, historyId)

        api.delete("/api/crontab/$crontabId/histories").expect(200)
        val historiesAfterClear = api.json(api.get("/api/crontab").expect(200))
            .first { it.path("id").asLong() == crontabId }
            .path("histories")
        assertTrue(
            historiesAfterClear.isArray && historiesAfterClear.size() == 0,
            "清理历史后 histories 应为空: $historiesAfterClear"
        )

        api.delete("/api/crontab/$crontabId").expect(200)

        executeCursorSyncWorkflow(
            api = api,
            mock = mock,
            workDir = workDir,
            accountId = accountId,
            screenshotsAlbumId = screenshotsAlbumId,
            baseConfig = config,
        )

        executeCloudPushWorkflow(
            api = api,
            mock = mock,
            workDir = workDir,
            accountId = accountId,
            cameraAlbumId = cameraAlbumId,
            screenshotsAlbumId = screenshotsAlbumId,
            baseConfig = config,
        )

        executeRecordingWorkflows(
            api = api,
            mock = mock,
            workDir = workDir,
            accountId = accountId,
            cameraAlbumId = cameraAlbumId,
            audioAlbumId = audioAlbumId,
            baseConfig = config,
        )

        executeDeletedMediaWorkflows(
            api = api,
            mock = mock,
            workDir = workDir,
            accountId = accountId,
            cameraAlbumId = cameraAlbumId,
            audioAlbumId = audioAlbumId,
            baseConfig = config,
        )

        executeTransientStorageErrorWorkflow(
            api = api,
            mock = mock,
            workDir = workDir,
            accountId = accountId,
            cameraAlbumId = cameraAlbumId,
            baseConfig = config,
        )

        val icloudAccountId = executeICloudWorkflow(api, mock, workDir, config)
        api.delete("/api/account/$accountId").expect(200)
        api.post(
            "/api/system-config/password",
            mapOf("oldPassword" to "e2e-password", "password" to "e2e-password-updated")
        ).expect(200)
        api.delete("/api/token").expect(200)
        api.get("/api/account").expect(401)
        return icloudAccountId
    }

    /**
     * 在应用进程内覆盖 iCloud 登录、双重认证、全量下载、位点增量和失效位点重建。
     * 会话恢复由下一个应用进程执行，以便 tracing agent 采集 validate。
     */
    private fun executeICloudWorkflow(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        baseConfig: Map<String, Any?>,
    ): Long {
        val login = api.json(
            api.post(
                "/api/icloud/login",
                mapOf(
                    "appleId" to "mock-apple@example.com",
                    "password" to "e2e-password",
                    "domain" to "com",
                    "nickname" to "Mock iCloud",
                ),
            ).expect(200)
        )
        assertEquals("MFA_REQUIRED", login.path("state").asText())
        val accountId = login.path("accountId").asLong()
        api.post("/api/icloud/$accountId/verify", mapOf("code" to "000000")).expect(400)
        assertEquals("MFA_REQUIRED", api.json(api.get("/api/icloud/$accountId/status").expect(200)).path("state").asText())
        // 验证码错误后无需重新输入密码，直接利用已保存凭据重新发送验证码
        val resent = api.json(
            api.post(
                "/api/icloud/login",
                mapOf(
                    "appleId" to "mock-apple@example.com",
                    "password" to "",
                    "domain" to "com",
                    "nickname" to "Mock iCloud",
                    "accountId" to accountId,
                ),
            ).expect(200)
        )
        assertEquals("MFA_REQUIRED", resent.path("state").asText())
        val verified = api.json(
            api.post("/api/icloud/$accountId/verify", mapOf("code" to "123456")).expect(200)
        )
        assertEquals("READY", verified.path("state").asText())
        assertEquals("com", api.json(api.get("/api/icloud/$accountId/status").expect(200)).path("domain").asText())
        // 已认证 iCloud 账号无需密码即可仅修改昵称
        val renamedICloud = api.json(
            api.post(
                "/api/icloud/login",
                mapOf(
                    "appleId" to "mock-apple@example.com",
                    "password" to "",
                    "domain" to "com",
                    "nickname" to "Mock iCloud Renamed",
                    "accountId" to accountId,
                ),
            ).expect(200)
        )
        assertEquals("READY", renamedICloud.path("state").asText())
        val accountsAfterRename = api.json(api.get("/api/account").expect(200))
        val icloudRow = accountsAfterRename.first { it.path("id").asLong() == accountId }
        assertEquals("Mock iCloud Renamed", icloudRow.path("nickname").asText())
        assertEquals("READY", icloudRow.path("authState").asText())

        val albums = api.json(api.get("/api/album/latest/$accountId").expect(200))
        val allPhotosId = findAlbumByName(albums, "所有照片")
        val tripId = findAlbumByName(albums, "旅行")
        assertEquals(6, albums.size())

        val fullConfig = LinkedHashMap(baseConfig).apply {
            this["targetPath"] = workDir.resolve("icloud-full").toString()
            this["downloadImages"] = true
            this["downloadVideos"] = true
            this["downloadAudios"] = false
            this["checkSha1"] = true
            this["notify"] = false
            this["rewriteExifTime"] = false
            this["rewriteFileSystemTime"] = false
        }
        val fullCrontabId = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf(
                    "name" to "iCloud Full E2E",
                    "description" to "iCloud full sync",
                    "enabled" to false,
                    "syncMode" to "FULL",
                    "config" to fullConfig,
                    "accountId" to accountId,
                    "albumIds" to listOf(allPhotosId, tripId),
                ),
            ).expect(200)
        ).path("id").asLong()
        api.post("/api/crontab/$fullCrontabId/executions").expect(200)
        assertICloudDownloads(
            api,
            awaitCompletedHistory(api, fullCrontabId),
            6,
            mapOf("icloud-e2e-photo\n" to 2, "icloud-e2e-alt\n" to 2, "icloud-e2e-video\n" to 2),
        )

        val changesPath = "/database/1/com.apple.photos.cloud/production/private/changes/zone"
        val changesBefore = mock.routeCount(changesPath)
        val cursorCrontabId = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf(
                    "name" to "iCloud Cursor E2E",
                    "description" to "iCloud cursor sync",
                    "enabled" to false,
                    "syncMode" to "CURSOR",
                    "config" to LinkedHashMap(fullConfig).apply {
                        this["targetPath"] = workDir.resolve("icloud-cursor").toString()
                    },
                    "accountId" to accountId,
                    "albumIds" to listOf(allPhotosId, tripId),
                ),
            ).expect(200)
        ).path("id").asLong()
        api.post("/api/crontab/$cursorCrontabId/executions").expect(200)
        val cursorHistoryId = awaitCompletedHistory(api, cursorCrontabId)
        assertICloudDownloads(
            api,
            cursorHistoryId,
            8,
            mapOf(
                "icloud-e2e-photo\n" to 2,
                "icloud-e2e-alt\n" to 2,
                "icloud-e2e-video\n" to 2,
                "icloud-e2e-delta\n" to 2,
            ),
        )
        api.post("/api/crontab/$cursorCrontabId/executions").expect(200)
        assertCompletedDetailCount(api, awaitCompletedHistory(api, cursorCrontabId, afterHistoryId = cursorHistoryId), 0)
        assertTrue(mock.routeCount(changesPath) >= changesBefore + 5)
        assertTrue(mock.routeCount("/database/1/com.apple.photos.cloud/production/private/records/lookup") >= 1)
        assertTrue(mock.routeCount("/appleauth/auth/signin/init") >= 1)
        assertTrue(mock.routeCount("/appleauth/auth/2sv/trust") >= 1)
        assertTrue(mock.routeCount("/setup/ws/1/accountLogin") >= 1)
        assertEquals(0, mock.routeCount("/setup/ws/1/validate"))
        api.delete("/api/crontab/$fullCrontabId").expect(200)
        api.delete("/api/crontab/$cursorCrontabId").expect(200)
        return accountId
    }

    private fun restoreICloudSession(api: ApiClient, mock: MockXiaomiApiServer, accountId: Long) {
        val signinInitBefore = mock.routeCount("/appleauth/auth/signin/init")
        val signinCompleteBefore = mock.routeCount("/appleauth/auth/signin/complete")
        val accountLoginBefore = mock.routeCount("/setup/ws/1/accountLogin")
        val validateBefore = mock.routeCount("/setup/ws/1/validate")
        api.get("/api/token?password=${api.encode("e2e-password-updated")}").expect(200)
        val albums = api.json(api.get("/api/album/latest/$accountId").expect(200))
        assertTrue(albums.any { it.path("name").asText() == "所有照片" })
        assertEquals(validateBefore + 1, mock.routeCount("/setup/ws/1/validate"), "会话恢复应通过 validate 复用既有会话")
        assertEquals(signinInitBefore, mock.routeCount("/appleauth/auth/signin/init"), "会话恢复不应重新发起 signin/init")
        assertEquals(signinCompleteBefore, mock.routeCount("/appleauth/auth/signin/complete"), "会话恢复不应重新发起 signin/complete")
        assertEquals(accountLoginBefore, mock.routeCount("/setup/ws/1/accountLogin"), "会话恢复不应重新发起 accountLogin")
        api.delete("/api/account/$accountId").expect(200)
        api.delete("/api/token").expect(200)
    }

    private fun assertICloudDownloads(api: ApiClient, historyId: Long, expected: Int, contents: Map<String, Int>) {
        val detailPage = api.json(
            api.get("/api/crontab/history/$historyId/details?pageIndex=0&pageSize=20").expect(200)
        )
        assertEquals(expected, detailPage.path("totalRowCount").asInt())
        val files = detailPage.path("rows").map { row ->
            assertTrue(row.path("downloadCompleted").asBoolean(), row.toString())
            assertTrue(row.path("sha1Verified").asBoolean(), row.toString())
            assertTrue(row.path("message").isMissingNode || row.path("message").isNull, row.toString())
            Files.readAllBytes(Path.of(row.path("filePath").asText())).toString(Charsets.UTF_8)
        }
        contents.forEach { (content, count) -> assertEquals(count, files.count { it == content }) }
    }

    private fun findAlbumByName(albums: JsonNode, name: String): Long {
        return albums.firstOrNull { it.path("name").asText() == name }?.path("id")?.asLong()
            ?: error("未找到相册 $name，响应: $albums")
    }

    /**
     * 覆盖 /mcp 端点：Bearer 鉴权、initialize/tools/list/tools/call 全 domain 调用，
     * 让 Native Image tracing agent 采集到 MCP 链路的反射与资源元数据。
     */
    private fun executeMcpWorkflow(api: ApiClient, crontabId: Long, historyId: Long) {
        val readOnlyCredential = api.json(
            api.post(
                "/api/mcp-token",
                mapOf("name" to "E2E 只读", "permission" to "READ_ONLY"),
            ).expect(200)
        )
        val triggerCredential = api.json(
            api.post(
                "/api/mcp-token",
                mapOf("name" to "E2E 允许触发", "permission" to "ALLOW_TRIGGER"),
            ).expect(200)
        )
        val readOnlyToken = readOnlyCredential.path("token").asText()
        val triggerToken = triggerCredential.path("token").asText()
        assertTrue(readOnlyToken.startsWith("xas_mcp_"))
        assertTrue(triggerToken.startsWith("xas_mcp_"))

        val credentials = api.json(api.get("/api/mcp-token").expect(200))
        assertEquals(2, credentials.size())
        assertTrue(credentials.all { !it.has("token") }, "Token 列表不应返回原始 Token: $credentials")
        assertEquals(
            setOf("READ_ONLY", "ALLOW_TRIGGER"),
            credentials.map { it.path("permission").asText() }.toSet(),
        )

        // 未携带或携带错误 token 的请求一律 401
        mcpRequest(api, null, null, 0, "initialize").expect(401)
        mcpRequest(api, "wrong-token", null, 0, "initialize").expect(401)

        fun initialize(token: String, id: Int): String? {
            val init = mcpRequest(
                api, token, null, id, "initialize",
                mapOf(
                    "protocolVersion" to "2025-06-18",
                    "capabilities" to emptyMap<String, Any>(),
                    "clientInfo" to mapOf("name" to "e2e", "version" to "0"),
                )
            ).expect(200)
            return init.headers.firstValue("mcp-session-id").orElse("").ifEmpty { null }
        }

        val readOnlySessionId = initialize(readOnlyToken, 0)

        mcpRequest(api, readOnlyToken, readOnlySessionId, null, "notifications/initialized").let {
            check(it.status == 200 || it.status == 202) { "notifications/initialized 返回 ${it.status}: ${it.body}" }
        }

        val tools = mcpResult(mcpRequest(api, readOnlyToken, readOnlySessionId, 1, "tools/list"))
        assertTrue(
            tools.path("result").path("tools").any { it.path("name").asText() == "xas_query" },
            "tools/list 应包含 xas_query: $tools"
        )

        var callId = 10
        fun callTool(
            token: String,
            sessionId: String?,
            arguments: Map<String, Any?>,
            expectError: Boolean = false,
        ): JsonNode {
            val protocolResponse = mcpResult(
                mcpRequest(
                    api, token, sessionId, callId++, "tools/call",
                    mapOf("name" to "xas_query", "arguments" to arguments)
                )
            )
            assertEquals(
                expectError,
                protocolResponse.path("result").path("isError").asBoolean(),
                "tools/call $arguments 错误状态不符合预期: $protocolResponse",
            )
            return protocolResponse
        }

        callTool(readOnlyToken, readOnlySessionId, mapOf("domain" to "album", "action" to "list"))
        callTool(readOnlyToken, readOnlySessionId, mapOf("domain" to "crontab", "action" to "list"))
        callTool(
            readOnlyToken,
            readOnlySessionId,
            mapOf(
                "domain" to "crontab", "action" to "get", "id" to crontabId.toString()
            )
        )
        callTool(
            readOnlyToken,
            readOnlySessionId,
            mapOf("domain" to "crontab_history", "action" to "list"),
        )
        callTool(
            readOnlyToken,
            readOnlySessionId,
            mapOf(
                "domain" to "crontab_history_detail", "action" to "list", "id" to historyId.toString()
            )
        )
        callTool(readOnlyToken, readOnlySessionId, mapOf("domain" to "system", "action" to "list"))

        callTool(
            readOnlyToken,
            readOnlySessionId,
            mapOf("domain" to "not_exist", "action" to "list"),
            expectError = true,
        )
        callTool(
            readOnlyToken,
            readOnlySessionId,
            mapOf("domain" to "album", "action" to "trigger"),
            expectError = true,
        )
        callTool(
            readOnlyToken,
            readOnlySessionId,
            mapOf(
                "domain" to "crontab", "action" to "trigger", "id" to crontabId.toString()
            ),
            expectError = true,
        )

        val triggerSessionId = initialize(triggerToken, 2)
        mcpRequest(api, triggerToken, triggerSessionId, null, "notifications/initialized").let {
            check(it.status == 200 || it.status == 202) { "notifications/initialized 返回 ${it.status}: ${it.body}" }
        }
        callTool(
            triggerToken,
            triggerSessionId,
            mapOf(
                "domain" to "crontab", "action" to "trigger", "id" to crontabId.toString()
            ),
        )
        awaitCompletedHistory(api, crontabId, afterHistoryId = historyId)

        closeMcpSession(api, readOnlyToken, readOnlySessionId)
        closeMcpSession(api, triggerToken, triggerSessionId)
        api.delete("/api/mcp-token/${readOnlyCredential.path("id").asLong()}").expect(200)
        api.delete("/api/mcp-token/${triggerCredential.path("id").asLong()}").expect(200)
        assertEquals(0, api.json(api.get("/api/mcp-token").expect(200)).size())
    }

    private fun closeMcpSession(api: ApiClient, token: String, sessionId: String?) {
        api.delete("/mcp", buildMap {
            put("Authorization", "Bearer $token")
            sessionId?.let { put("mcp-session-id", it) }
        })
    }

    private fun mcpRequest(
        api: ApiClient,
        token: String?,
        sessionId: String?,
        id: Int?,
        method: String,
        params: Any? = null,
    ): ApiClient.Response {
        val body = linkedMapOf<String, Any?>("jsonrpc" to "2.0", "method" to method)
        id?.let { body["id"] = it }
        params?.let { body["params"] = it }
        val headers = buildMap {
            put("Accept", "application/json, text/event-stream")
            token?.let { put("Authorization", "Bearer $it") }
            sessionId?.let { put("mcp-session-id", it) }
        }
        return api.postOnNewConnection("/mcp", body, headers)
    }

    private fun mcpResult(response: ApiClient.Response): JsonNode {
        val contentType = response.headers.firstValue("Content-Type").orElse("")
        val payload = if (contentType.contains("text/event-stream")) {
            response.body.lineSequence()
                .filter { it.startsWith("data:") }
                .map { it.removePrefix("data:").trim() }
                .lastOrNull() ?: throw AssertionError("SSE 响应无 data 行: ${response.body}")
        } else {
            response.body
        }
        return mcpJson.readTree(payload)
    }

    /**
     * 位点同步模式（CURSOR）：新相册按 albumId tag=0 回放，已有基线相册走 groupId=0 全库实时流按 syncTag 翻页拉流。
     * 覆盖：首轮 tag=0 回放、无变更单次全库空页、增量翻页位点推进、清理历史后重置回放。
     * 使用空相册 Screenshots(remoteKey=2)，与相册 1 的既有断言完全隔离。
     */
    private fun executeCursorSyncWorkflow(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        accountId: Long,
        screenshotsAlbumId: Long,
        baseConfig: LinkedHashMap<String, Any?>,
    ) {
        val cursorConfig = LinkedHashMap(baseConfig).apply {
            this["targetPath"] = workDir.resolve("cursor-downloads").toString()
            this["downloadImages"] = true
            this["downloadVideos"] = false
            this["downloadAudios"] = false
            this["notify"] = false
            this["skipExistingFile"] = false
        }
        val cursorCrontab = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf<String, Any?>(
                    "name" to "Cursor Sync E2E",
                    "description" to "allitems cursor stream (groupId=0 incremental)",
                    "enabled" to false,
                    "syncMode" to "CURSOR",
                    "config" to cursorConfig,
                    "accountId" to accountId,
                    "albumIds" to listOf(screenshotsAlbumId),
                )
            ).expect(200)
        )
        val cursorCrontabId = cursorCrontab.path("id").asLong()

        // 第一轮：无位点基线 → 单相册 tag=0 回放，空相册单页即追平到全局水位 2
        api.post("/api/crontab/$cursorCrontabId/executions").expect(200)
        val firstHistoryId = awaitCompletedHistory(api, cursorCrontabId)
        assertCompletedDetailCount(api, firstHistoryId, 0)
        assertEquals(listOf("0"), mock.allItemsTags(2), "首轮应从单相册 tag=0 回放")
        assertEquals(emptyList<String>(), mock.allItemsTags(0), "首轮无基线不应调用 groupId=0")

        // 第二轮：已有位点基线 2 → 走 groupId=0 单次轻量空页探测，不触发单相册回放
        api.post("/api/crontab/$cursorCrontabId/executions").expect(200)
        val secondHistoryId = awaitCompletedHistory(api, cursorCrontabId, afterHistoryId = firstHistoryId)
        assertEquals(listOf("0"), mock.allItemsTags(2), "已有基线不应再走单相册回放")
        assertEquals(listOf("2"), mock.allItemsTags(0), "无变更时应通过 groupId=0 单次探测追平")

        // 云端新增 3 个资产（全局 tag 2,3,4）→ groupId=0 按位点增量翻页拉取；allItemsPageSize=2 → 两页 2→4→5
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 2,
                        "count" to 3,
                        "template" to mapOf(
                            "type" to "image",
                            "fileName" to "cursor.jpg",
                            "dateTaken" to 1714651200000L,
                            "size" to 28,
                            "sha1Mode" to "exact",
                            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                        ),
                    ),
                )
            )
        )
        api.post("/api/crontab/$cursorCrontabId/executions").expect(200)
        val thirdHistoryId = awaitCompletedHistory(api, cursorCrontabId, afterHistoryId = secondHistoryId)
        assertCompletedDetailCount(api, thirdHistoryId, 3)
        assertEquals(
            listOf("2", "2", "4"),
            mock.allItemsTags(0),
            "增量拉流应通过 groupId=0 从上次位点翻页推进",
        )

        // 清理下载历史 → 位点随之清零 → 下一轮重新走单相册 tag=0 回放（两页 0→4）
        api.delete("/api/crontab/$cursorCrontabId/histories").expect(200)
        api.post("/api/crontab/$cursorCrontabId/executions").expect(200)
        val fourthHistoryId = awaitCompletedHistory(api, cursorCrontabId, afterHistoryId = thirdHistoryId)
        assertCompletedDetailCount(api, fourthHistoryId, 3)
        assertEquals(
            listOf("0", "0", "4"),
            mock.allItemsTags(2),
            "清理历史后应重新从单相册 tag=0 回放",
        )

        // 中途新勾选一个自定义大 ID 无基线相册（albumId=10001，allitems 返回字符串 groupId="10001"）：
        // 仅对新相册走单相册 tag=0 回放，已建立基线的 Screenshots(2) 不重放，且与 Camera(1) 完全隔离
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "createAlbum",
                        "userId" to "mock-user",
                        "album" to mapOf("albumId" to 10001, "name" to "WeChat"),
                    ),
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 10001,
                        "count" to 1,
                        "template" to mapOf(
                            "type" to "image",
                            "fileName" to "wechat-init.jpg",
                            "dateTaken" to 1714651250000L,
                            "size" to 28,
                            "sha1Mode" to "exact",
                            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                        ),
                    ),
                )
            )
        )
        val refreshedAlbums = api.json(api.get("/api/album/latest/$accountId").expect(200))
        val wechatAlbumId = refreshedAlbums.first { it.path("remoteKey").asText() == "10001" }.path("id").asLong()

        api.put(
            "/api/crontab/$cursorCrontabId",
            mapOf("albumIds" to listOf(screenshotsAlbumId, wechatAlbumId))
        ).expect(200)
        api.post("/api/crontab/$cursorCrontabId/executions").expect(200)
        val fifthHistoryId = awaitCompletedHistory(api, cursorCrontabId, afterHistoryId = fourthHistoryId)
        assertCompletedDetailCount(api, fifthHistoryId, 1)
        assertEquals(listOf("0"), mock.allItemsTags(10001), "新勾选相册应走单相册 tag=0 回放")
        assertEquals(listOf("0", "0", "4"), mock.allItemsTags(2), "已有基线相册不应重新单相册回放")

        // 两相册交错新增资产（数字 groupId=2 与字符串 groupId="10001"）→ 通过 groupId=0 单流一次拉齐全部变更
        val globalTagsBeforeMulti = mock.allItemsTags(0).size
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 10001,
                        "count" to 1,
                        "template" to mapOf(
                            "type" to "image",
                            "fileName" to "multi-wechat.jpg",
                            "dateTaken" to 1714651300000L,
                            "size" to 28,
                            "sha1Mode" to "exact",
                            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                        ),
                    ),
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 2,
                        "count" to 1,
                        "template" to mapOf(
                            "type" to "image",
                            "fileName" to "multi-shot.jpg",
                            "dateTaken" to 1714651301000L,
                            "size" to 28,
                            "sha1Mode" to "exact",
                            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                        ),
                    ),
                )
            )
        )
        api.post("/api/crontab/$cursorCrontabId/executions").expect(200)
        val sixthHistoryId = awaitCompletedHistory(api, cursorCrontabId, afterHistoryId = fifthHistoryId)
        assertCompletedDetailCount(api, sixthHistoryId, 2)
        assertEquals(listOf("0"), mock.allItemsTags(10001), "多相册增量同步不应再回退单相册拉流")
        assertEquals(listOf("0", "0", "4"), mock.allItemsTags(2), "多相册增量同步不应再回退单相册拉流")
        assertTrue(mock.allItemsTags(0).size > globalTagsBeforeMulti, "多相册增量同步应通过 groupId=0 单流完成")

        assertEquals(0, mock.timelineCount(2), "位点模式不应请求相册 timeline")
        api.delete("/api/crontab/$cursorCrontabId").expect(200)
    }

    /**
     * 小米云实时事件触发（MiPush）E2E：
     * 1. 非法组合（非 CURSOR 开启 subscribeCloudEvents）被服务端拒绝；
     * 2. 启用 CURSOR + subscribeCloudEvents 后自动换取 sid=micloud 凭据并建立 MiPush 长连接；
     * 3. 未勾选相册变更触发推送后经 allitems(groupId=0) 实时预检跳过，不产生空历史；
     * 4. 勾选相册新增资产后经 MiPush 自动触发增量下载与通知；
     * 5. 勾选相册仅删除资产时推送触发推进位点并完成同步（0 资产明细）；
     * 6. 删除任务后自动断开 MiPush 长连接。
     */
    private fun executeCloudPushWorkflow(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        accountId: Long,
        cameraAlbumId: Long,
        screenshotsAlbumId: Long,
        baseConfig: LinkedHashMap<String, Any?>,
    ) {
        val pushConfig = LinkedHashMap(baseConfig).apply {
            this["targetPath"] = workDir.resolve("push-downloads").toString()
            this["downloadImages"] = true
            this["downloadVideos"] = false
            this["downloadAudios"] = false
            this["notify"] = true
            this["skipExistingFile"] = false
            this["subscribeCloudEvents"] = true
        }

        // FULL 模式不允许开启云端事件触发
        val rejected = api.post(
            "/api/crontab",
            linkedMapOf<String, Any?>(
                "name" to "Invalid Push Full",
                "description" to "should fail",
                "enabled" to true,
                "syncMode" to "FULL",
                "config" to pushConfig,
                "accountId" to accountId,
                "albumIds" to listOf(screenshotsAlbumId),
            )
        )
        assertTrue(rejected.status >= 400, "FULL 模式开启云端事件触发应被拒绝，实际状态: ${rejected.status}")

        val pushCrontabId = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf<String, Any?>(
                    "name" to "Cloud Push E2E",
                    "description" to "MiPush real-time incremental sync",
                    "enabled" to true,
                    "syncMode" to "CURSOR",
                    "config" to pushConfig,
                    "accountId" to accountId,
                    "albumIds" to listOf(screenshotsAlbumId),
                )
            ).expect(200)
        ).path("id").asLong()

        // 验证 Passport 换取 sid=micloud 凭据并成功建立 MiPush 长连接
        mock.awaitPushActiveConnections(1)
        assertTrue(mock.routeCount("/pass/serviceLogin") >= 1)
        assertTrue(mock.routeCount("/mock/push-token") >= 1)
        assertTrue(mock.stats().path("pushCBinds").asLong() >= 1)

        // 先手动执行一轮建立位点基线（仅勾选 Screenshots 相册）
        val notifyBeforeBaseline = mock.routeCount("/_control/v1/notify")
        api.post("/api/crontab/$pushCrontabId/executions").expect(200)
        val baselineHistoryId = awaitCompletedHistory(api, pushCrontabId)
        mock.awaitRouteCountAtLeast("/_control/v1/notify", notifyBeforeBaseline + 1)

        // 未勾选的 Camera(albumId=1) 连续两次产生变更：
        // 1) 均经 allitems(groupId=0) 实时预检跳过，不依赖 album/full，也不新建历史/发通知；
        // 2) 第二次预检起点 tag 应已推进（checkedWatermarks 生效，不重复扫描第一次未选变更）。
        val allItemsBeforeSkip = mock.routeCount("/gallery/allitems")
        val albumFullBeforeSkip = mock.routeCount("/gallery/album/full")
        val notifyBeforeSkip = mock.stats().path("notifications").asLong()
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 1,
                        "count" to 1,
                        "template" to mapOf(
                            "type" to "image",
                            "fileName" to "push-unselected-1.jpg",
                            "dateTaken" to 1714737600000L,
                            "size" to 28,
                            "sha1Mode" to "exact",
                            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                        ),
                    )
                )
            )
        )
        mock.awaitRouteCountAtLeast("/gallery/allitems", allItemsBeforeSkip + 1)
        Thread.sleep(300)
        val firstSkipTag = mock.allItemsTags(0).last().toLong()

        val allItemsBeforeSecondSkip = mock.routeCount("/gallery/allitems")
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 1,
                        "count" to 1,
                        "template" to mapOf(
                            "type" to "image",
                            "fileName" to "push-unselected-2.jpg",
                            "dateTaken" to 1714737601000L,
                            "size" to 28,
                            "sha1Mode" to "exact",
                            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                        ),
                    )
                )
            )
        )
        mock.awaitRouteCountAtLeast("/gallery/allitems", allItemsBeforeSecondSkip + 1)
        Thread.sleep(300)
        val secondSkipTag = mock.allItemsTags(0).last().toLong()
        assertTrue(secondSkipTag > firstSkipTag, "连续未选相册预检应推进起点位点: first=$firstSkipTag, second=$secondSkipTag")
        assertEquals(albumFullBeforeSkip, mock.routeCount("/gallery/album/full"), "MiPush 预检不应依赖滞后的 album/full")
        val historiesAfterSkip = api.json(
            api.get("/api/crontab/$pushCrontabId/histories?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(1, historiesAfterSkip.path("totalRowCount").asInt(), "未勾选相册变更不应创建空历史记录: $historiesAfterSkip")
        assertEquals(notifyBeforeSkip, mock.stats().path("notifications").asLong(), "未勾选相册变更不应触发通知")

        // 勾选的 Screenshots(albumId=2) 新增资产：无需手动执行，MiPush 应自动触发增量同步与下载
        val addedId = mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 2,
                        "count" to 1,
                        "template" to mapOf(
                            "type" to "image",
                            "fileName" to "push-realtime.jpg",
                            "dateTaken" to 1714824000000L,
                            "size" to 28,
                            "sha1Mode" to "exact",
                            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                        ),
                    )
                )
            )
        ).path("affectedIds").first().asLong()

        val pushedHistoryId = awaitCompletedHistory(api, pushCrontabId, afterHistoryId = baselineHistoryId)
        assertCompletedDetailCount(api, pushedHistoryId, 1)
        mock.awaitRouteCountAtLeast("/_control/v1/notify", notifyBeforeSkip + 1)

        // 勾选相册仅发生云端删除：推送触发同步推进位点，产生 0 条待下载明细
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "deleteAssets",
                        "userId" to "mock-user",
                        "albumId" to 2,
                        "ids" to listOf(addedId),
                    )
                )
            )
        )
        val deleteHistoryId = awaitCompletedHistory(api, pushCrontabId, afterHistoryId = pushedHistoryId)
        assertCompletedDetailCount(api, deleteHistoryId, 0)

        // 删除任务后，MiPush 长连接应自动释放
        api.delete("/api/crontab/$pushCrontabId").expect(200)
        mock.awaitPushActiveConnections(0)
        // 清理测试中新增到 Camera 的 2 张资产，避免影响后续测试断言
        val cameraState = mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "deleteAssets",
                        "userId" to "mock-user",
                        "albumId" to 1,
                        "count" to 2,
                        "selection" to "newest",
                    )
                )
            )
        )
        assertEquals(2, cameraState.path("affectedIds").size())
        assertTrue(cameraAlbumId > 0)
    }

    private fun executeRecordingWorkflows(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        accountId: Long,
        cameraAlbumId: Long,
        audioAlbumId: Long,
        baseConfig: LinkedHashMap<String, Any?>,
    ) {
        val recordingConfig = LinkedHashMap(baseConfig).apply {
            this["targetPath"] = workDir.resolve("recording-downloads").toString()
            this["downloadImages"] = false
            this["downloadVideos"] = false
            this["downloadAudios"] = true
            this["notify"] = false
        }
        val recordingCrontab = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf<String, Any?>(
                    "name" to "Recording API E2E",
                    "description" to "Recorder is independent from gallery",
                    "enabled" to false,
                    "syncMode" to "TIMELINE",
                    "config" to recordingConfig,
                    "accountId" to accountId,
                    "albumIds" to listOf(audioAlbumId),
                )
            ).expect(200)
        )
        val recordingCrontabId = recordingCrontab.path("id").asLong()
        api.post("/api/crontab/$recordingCrontabId/executions").expect(200)
        val recordingHistoryId = awaitCompletedHistory(api, recordingCrontabId)
        assertCompletedDetailCount(api, recordingHistoryId, 1)
        api.delete("/api/crontab/$recordingCrontabId").expect(200)

        val mixedConfig = LinkedHashMap(baseConfig).apply {
            this["targetPath"] = workDir.resolve("mixed-downloads").toString()
            this["downloadImages"] = true
            this["downloadVideos"] = false
            this["downloadAudios"] = true
            this["notify"] = false
        }
        val mixedCrontab = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf<String, Any?>(
                    "name" to "Mixed API E2E",
                    "description" to "Gallery and recorder full refresh",
                    "enabled" to false,
                    "syncMode" to "TIMELINE",
                    "config" to mixedConfig,
                    "accountId" to accountId,
                    "albumIds" to listOf(cameraAlbumId, audioAlbumId),
                )
            ).expect(200)
        )
        val mixedCrontabId = mixedCrontab.path("id").asLong()
        api.post("/api/crontab/$mixedCrontabId/executions").expect(200)
        val mixedHistoryId = awaitCompletedHistory(api, mixedCrontabId)
        assertCompletedDetailCount(api, mixedHistoryId, 2)
        api.delete("/api/crontab/$mixedCrontabId").expect(200)

        assertTrue(mock.routeCount("/sfs/ns/recorder/dir/0/list") >= 3)
        assertTrue(mock.routePrefixCount("/sfs/ns/recorder/file/201/cb/") >= 2)
        assertEquals(0, mock.timelineCount(-1), "录音是独立远端资源，不应请求 gallery timeline 的 -1")
        assertTrue(mock.timelineCount(1) >= 1, "混合任务应只为真实相册请求时间线")
    }

    /**
     * 云端已删除资产（列表仍可见但 storage 不可用）的下载应被优雅跳过，
     * 而不是抛异常导致流水线在每个周期反复失败。
     * 相册删除 → code=50050；录音删除 → code=50202；两者均 retriable=false。
     */
    private fun executeDeletedMediaWorkflows(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        accountId: Long,
        cameraAlbumId: Long,
        audioAlbumId: Long,
        baseConfig: LinkedHashMap<String, Any?>,
    ) {
        // ============ 相册：storage 返回 code=50050 ============
        val galleryConfig = LinkedHashMap(baseConfig).apply {
            this["targetPath"] = workDir.resolve("deleted-gallery-downloads").toString()
            this["downloadImages"] = true
            this["downloadVideos"] = false
            this["downloadAudios"] = false
            this["notify"] = false
            this["skipExistingFile"] = false
        }
        val galleryCrontab = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf<String, Any?>(
                    "name" to "Deleted Gallery E2E",
                    "description" to "云端已删除的相册资产应被跳过而非反复失败",
                    "enabled" to false,
                    "syncMode" to "FULL",
                    "config" to galleryConfig,
                    "accountId" to accountId,
                    "albumIds" to listOf(cameraAlbumId),
                )
            ).expect(200)
        )
        val galleryCrontabId = galleryCrontab.path("id").asLong()

        // 第一轮：正常下载资产 101
        api.post("/api/crontab/$galleryCrontabId/executions").expect(200)
        awaitCompletedHistory(api, galleryCrontabId)

        // 云端新增资产 103 后被删除：仍出现在列表中，但 storage 返回 code=50050
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 1,
                        "assets" to listOf(
                            mapOf(
                                "id" to 103,
                                "type" to "image",
                                "fileName" to "deleted-photo.jpg",
                                "dateTaken" to 1714651200000L,
                                "size" to 28,
                                "sha1Mode" to "exact",
                                "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                            )
                        ),
                    ),
                    mapOf(
                        "op" to "markDeleted",
                        "userId" to "mock-user",
                        "albumId" to 1,
                        "ids" to listOf(103),
                    ),
                )
            )
        )

        // 清空下载历史，让 101 与 103 同时进入第二轮流水线
        api.delete("/api/crontab/$galleryCrontabId/histories").expect(200)
        api.post("/api/crontab/$galleryCrontabId/executions").expect(200)
        val galleryHistoryId = awaitCompletedHistory(api, galleryCrontabId)
        val galleryDetails = api.json(
            api.get("/api/crontab/history/$galleryHistoryId/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(2, galleryDetails.path("totalRowCount").asInt())
        galleryDetails.path("rows").forEach { detail ->
            assertTrue(detail.path("downloadCompleted").asBoolean(), "资产 ${detail.path("asset").path("id")} 应标记下载完成")
            assertTrue(detail.path("message").isMissingNode || detail.path("message").isNull, "跳过不应产生错误消息")
        }
        val deletedGalleryId = findAssetId(api, cameraAlbumId, "103")
        val deletedGallery = galleryDetails.path("rows").first { it.path("asset").path("id").asText() == deletedGalleryId }
        assertFalse(Files.exists(Path.of(deletedGallery.path("filePath").asText())), "已删除资产不应产出文件")
        assertEquals(0, mock.routePrefixCount("/mock/oss/103"), "已删除资产不应请求 OSS 签名直链")
        api.delete("/api/crontab/$galleryCrontabId").expect(200)

        // ============ 录音：storage 返回 code=50202 ============
        val recordingConfig = LinkedHashMap(baseConfig).apply {
            this["targetPath"] = workDir.resolve("deleted-recording-downloads").toString()
            this["downloadImages"] = false
            this["downloadVideos"] = false
            this["downloadAudios"] = true
            this["notify"] = false
            this["skipExistingFile"] = false
        }
        val recordingCrontab = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf<String, Any?>(
                    "name" to "Deleted Recording E2E",
                    "description" to "云端已删除的录音应被跳过而非反复失败",
                    "enabled" to false,
                    "syncMode" to "FULL",
                    "config" to recordingConfig,
                    "accountId" to accountId,
                    "albumIds" to listOf(audioAlbumId),
                )
            ).expect(200)
        )
        val recordingCrontabId = recordingCrontab.path("id").asLong()

        api.post("/api/crontab/$recordingCrontabId/executions").expect(200)
        awaitCompletedHistory(api, recordingCrontabId)

        // 云端新增录音 301 后被删除：列表可见，storage 返回 code=50202
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "addRecordings",
                        "userId" to "mock-user",
                        "recordings" to listOf(
                            mapOf(
                                "id" to 301,
                                "fileName" to "deleted-recording.m4a",
                                "recordingType" to 0,
                                "createTime" to 1714651200000L,
                                "size" to 28,
                                "sha1Mode" to "exact",
                                "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                            )
                        ),
                    ),
                    mapOf(
                        "op" to "markDeleted",
                        "userId" to "mock-user",
                        "ids" to listOf(301),
                    ),
                )
            )
        )

        api.delete("/api/crontab/$recordingCrontabId/histories").expect(200)
        api.post("/api/crontab/$recordingCrontabId/executions").expect(200)
        val recordingHistoryId = awaitCompletedHistory(api, recordingCrontabId)
        val recordingDetails = api.json(
            api.get("/api/crontab/history/$recordingHistoryId/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(2, recordingDetails.path("totalRowCount").asInt())
        recordingDetails.path("rows").forEach { detail ->
            assertTrue(detail.path("downloadCompleted").asBoolean(), "资产 ${detail.path("asset").path("id")} 应标记下载完成")
            assertTrue(detail.path("message").isMissingNode || detail.path("message").isNull, "跳过不应产生错误消息")
        }
        val deletedRecordingId = findAssetId(api, audioAlbumId, "301")
        val deletedRecording = recordingDetails.path("rows").first { it.path("asset").path("id").asText() == deletedRecordingId }
        assertFalse(Files.exists(Path.of(deletedRecording.path("filePath").asText())), "已删除录音不应产出文件")
        assertEquals(0, mock.routePrefixCount("/mock/oss/301"), "已删除录音不应请求 OSS 签名直链")
        api.delete("/api/crontab/$recordingCrontabId").expect(200)
    }

    /**
     * storage 返回 retriable=true 的瞬时错误时，资产应被记录为失败并在下一个周期重试，
     * 错误恢复后下载成功——区别于 retriable=false 的永久跳过。
     */
    private fun executeTransientStorageErrorWorkflow(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        accountId: Long,
        cameraAlbumId: Long,
        baseConfig: LinkedHashMap<String, Any?>,
    ) {
        val config = LinkedHashMap(baseConfig).apply {
            this["targetPath"] = workDir.resolve("transient-downloads").toString()
            this["downloadImages"] = true
            this["downloadVideos"] = false
            this["downloadAudios"] = false
            this["notify"] = false
            this["skipExistingFile"] = false
        }
        val crontab = api.json(
            api.post(
                "/api/crontab",
                linkedMapOf<String, Any?>(
                    "name" to "Transient Storage Error E2E",
                    "description" to "retriable=true 的瞬时错误应在下个周期重试并最终成功",
                    "enabled" to false,
                    "syncMode" to "FULL",
                    "config" to config,
                    "accountId" to accountId,
                    "albumIds" to listOf(cameraAlbumId),
                )
            ).expect(200)
        )
        val crontabId = crontab.path("id").asLong()

        // 第一轮：基线运行（相册中此时还有上一场景遗留的已删除资产，应被跳过而非失败）
        api.post("/api/crontab/$crontabId/executions").expect(200)
        val baselineHistoryId = awaitCompletedHistory(api, crontabId)

        // 注入瞬时错误：资产 104 的 storage 返回 code=50051, retriable=true
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "addAssets",
                        "userId" to "mock-user",
                        "albumId" to 1,
                        "assets" to listOf(
                            mapOf(
                                "id" to 104,
                                "type" to "image",
                                "fileName" to "transient-photo.jpg",
                                "dateTaken" to 1714651200000L,
                                "size" to 28,
                                "sha1Mode" to "exact",
                                "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
                            )
                        ),
                    ),
                    mapOf(
                        "op" to "setStorageError",
                        "userId" to "mock-user",
                        "albumId" to 1,
                        "ids" to listOf(104),
                        "code" to 50051,
                        "retriable" to true,
                        "description" to "系统繁忙，请稍后重试",
                        "reason" to "service busy",
                    ),
                )
            )
        )

        // 第二轮：104 下载失败，应记录错误消息且不标记完成，但流水线整体正常结束
        api.post("/api/crontab/$crontabId/executions").expect(200)
        val failedHistoryId = awaitCompletedHistory(api, crontabId, afterHistoryId = baselineHistoryId)
        val failedDetails = api.json(
            api.get("/api/crontab/history/$failedHistoryId/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(1, failedDetails.path("totalRowCount").asInt())
        val failedDetail = failedDetails.path("rows").first()
        val retryAssetId = findAssetId(api, cameraAlbumId, "104")
        assertEquals(retryAssetId, failedDetail.path("asset").path("id").asText())
        assertFalse(failedDetail.path("downloadCompleted").asBoolean(), "瞬时错误不应标记下载完成")
        assertTrue(failedDetail.path("message").asText().contains("50051"), "失败消息应包含错误码")

        // 云端恢复后，下一周期应重试并下载成功
        mock.mutate(
            mapOf(
                "operations" to listOf(
                    mapOf(
                        "op" to "setStorageError",
                        "userId" to "mock-user",
                        "albumId" to 1,
                        "ids" to listOf(104),
                        "code" to 0,
                    )
                )
            )
        )
        api.post("/api/crontab/$crontabId/executions").expect(200)
        val recoveredHistoryId = awaitCompletedHistory(api, crontabId, afterHistoryId = failedHistoryId)
        val recoveredDetails = api.json(
            api.get("/api/crontab/history/$recoveredHistoryId/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(1, recoveredDetails.path("totalRowCount").asInt())
        val recoveredDetail = recoveredDetails.path("rows").first()
        assertEquals(retryAssetId, recoveredDetail.path("asset").path("id").asText())
        assertTrue(recoveredDetail.path("downloadCompleted").asBoolean(), "恢复后应下载成功")
        assertTrue(recoveredDetail.path("message").isMissingNode || recoveredDetail.path("message").isNull)
        assertTrue(Files.exists(Path.of(recoveredDetail.path("filePath").asText())), "恢复后应产出文件")
        assertTrue(mock.routePrefixCount("/mock/oss/104") >= 1, "恢复后应请求 OSS 签名直链")
        api.delete("/api/crontab/$crontabId").expect(200)
    }

    @Test
    fun oidcAuthAndIndependentSwitchWorkflow() {
        val workDir = Files.createTempDirectory("xiaomi-oidc-e2e-")
        try {
            MockXiaomiApiServer.start().use { mock ->
                val issuerUrl = "${mock.baseUrl}/oidc"
                ApplicationProcess.start(mock.baseUrl, workDir).use { application ->
                    try {
                        executeOidcWorkflow(application.api, mock, issuerUrl)
                    } catch (e: Throwable) {
                        throw AssertionError("OIDC E2E 执行失败: ${e.message}\n\n应用日志:\n${application.logs()}", e)
                    }
                }

                // 使用应急环境变量重启，验证即使密码登录被关闭也能恢复登录并完成清理
                ApplicationProcess.start(
                    mock.baseUrl,
                    workDir,
                    extraEnvironment = mapOf("XAS_FORCE_ALLOW_PASSWORD_LOGIN" to "true"),
                ).use { recovery ->
                    try {
                        val api = recovery.api
                        val methods = api.json(api.get("/api/auth/methods").expect(200))
                        assertTrue(methods.path("passwordEnabled").asBoolean())
                        assertTrue(methods.path("passwordForcedByEnv").asBoolean())
                        assertFalse(methods.path("passkeyEnabled").asBoolean())
                        assertTrue(methods.path("oidcAvailable").asBoolean())

                        // 应急密码登录放行
                        api.get("/api/token?password=${api.encode("e2e-password")}").expect(200)

                        // 重新启用密码登录后，允许解绑最后一个 OIDC 账号且自动关闭 OIDC 登录
                        api.post(
                            "/api/auth/settings",
                            mapOf(
                                "passwordLoginEnabled" to true,
                                "passkeyLoginEnabled" to true,
                                "oidcLoginEnabled" to true,
                            ),
                        ).expect(200)

                        val bindings = api.json(api.get("/api/oidc/bindings").expect(200))
                        assertEquals(1, bindings.size())
                        val lastId = bindings.first().path("id").asLong()
                        api.delete("/api/oidc/bindings/$lastId").expect(200)

                        val finalSettings = api.json(api.get("/api/auth/settings").expect(200))
                        assertFalse(finalSettings.path("oidcLoginEnabled").asBoolean())
                        assertEquals(0, finalSettings.path("oidcBindingCount").asInt())
                    } catch (e: Throwable) {
                        throw AssertionError("OIDC 应急恢复 E2E 失败: ${e.message}\n\n应用日志:\n${recovery.logs()}", e)
                    }
                }

                mock.assertNoUnexpectedRequests()
            }
        } finally {
            deleteRecursively(workDir)
        }
    }

    private fun executeOidcWorkflow(api: ApiClient, mock: MockXiaomiApiServer, issuerUrl: String) {
        // 1. 初始化并密码登录
        val preInitMethods = api.json(api.get("/api/auth/methods").expect(200))
        assertFalse(preInitMethods.path("init").asBoolean())

        api.post("/api/system-config", mapOf("password" to "e2e-password")).expect(200)
        api.get("/api/token?password=${api.encode("e2e-password")}").expect(200)

        val initialSettings = api.json(api.get("/api/auth/settings").expect(200))
        assertTrue(initialSettings.path("passwordLoginEnabled").asBoolean())
        assertTrue(initialSettings.path("passkeyLoginEnabled").asBoolean())
        assertFalse(initialSettings.path("oidcLoginEnabled").asBoolean())

        // 2. 测试 Discovery 并保存 OIDC 配置
        val discovery = api.json(
            api.post("/api/oidc/config/test", mapOf("issuerUrl" to issuerUrl)).expect(200)
        )
        assertEquals(issuerUrl, discovery.path("issuer").asText())

        val savedCfg = api.json(
            api.post(
                "/api/oidc/config",
                mapOf(
                    "displayName" to "Mock IdP",
                    "issuerUrl" to issuerUrl,
                    "clientId" to "xas-e2e-client",
                    "clientSecret" to "xas-e2e-secret",
                    "scopes" to "openid profile email",
                    "redirectUri" to "",
                ),
            ).expect(200)
        )
        assertTrue(savedCfg.path("hasClientSecret").asBoolean())
        assertFalse(savedCfg.has("clientSecret"))

        // 未绑定前不能开启 OIDC，也不能关闭密码登录
        api.post(
            "/api/auth/settings",
            mapOf("passwordLoginEnabled" to true, "passkeyLoginEnabled" to true, "oidcLoginEnabled" to true),
        ).expect(400)
        api.post(
            "/api/auth/settings",
            mapOf("passwordLoginEnabled" to false, "passkeyLoginEnabled" to true, "oidcLoginEnabled" to false),
        ).expect(400)

        // 3. 首次绑定必须验证本地密码
        mock.setOidcUser(
            mapOf(
                "sub" to "mock-oidc-admin",
                "email" to "admin@example.com",
                "username" to "mockadmin",
                "name" to "Mock Admin",
                "clientSecret" to "xas-e2e-secret",
            )
        )
        api.post("/api/oidc/bind/start", mapOf("password" to null, "name" to "主管理员")).expect(400)
        api.post("/api/oidc/bind/start", mapOf("password" to "wrong-password", "name" to "主管理员")).expect(401)

        val bindStart1 = api.json(
            api.post("/api/oidc/bind/start", mapOf("password" to "e2e-password", "name" to "主管理员")).expect(200)
        )
        val bindResult1 = completeOidcRedirectFlow(api, bindStart1.path("authorizationUrl").asText())
        assertEquals("/#/dashboard/setting?section=oidc&oidcBind=success", bindResult1)

        val bindingsAfterFirst = api.json(api.get("/api/oidc/bindings").expect(200))
        assertEquals(1, bindingsAfterFirst.size())
        assertEquals("主管理员", bindingsAfterFirst.first().path("name").asText())
        assertEquals("admin@example.com", bindingsAfterFirst.first().path("email").asText())
        assertTrue(bindingsAfterFirst.first().path("matchesCurrentIssuer").asBoolean())

        // 4. 第二次绑定无需再次输入密码
        mock.setOidcUser(
            mapOf(
                "sub" to "mock-oidc-backup",
                "email" to "backup@example.com",
                "username" to "backup",
                "name" to "Backup Identity",
                "clientSecret" to "xas-e2e-secret",
            )
        )
        val bindStart2 = api.json(
            api.post("/api/oidc/bind/start", mapOf("password" to null, "name" to null)).expect(200)
        )
        assertEquals(
            "/#/dashboard/setting?section=oidc&oidcBind=success",
            completeOidcRedirectFlow(api, bindStart2.path("authorizationUrl").asText()),
        )

        val bindingsAfterSecond = api.json(api.get("/api/oidc/bindings").expect(200))
        assertEquals(2, bindingsAfterSecond.size())
        val backupId = bindingsAfterSecond.first { it.path("subject").asText() == "mock-oidc-backup" }.path("id").asLong()
        api.post("/api/oidc/bindings/$backupId/name", mapOf("name" to "备用管理员")).expect(200)

        // 5. 开启 OIDC，关闭密码和 Passkey，测试未绑定拒绝 + 已绑定登录 + 独立开关生效
        val oidcOnlySettings = api.json(
            api.post(
                "/api/auth/settings",
                mapOf("passwordLoginEnabled" to false, "passkeyLoginEnabled" to false, "oidcLoginEnabled" to true),
            ).expect(200)
        )
        assertFalse(oidcOnlySettings.path("passwordLoginEnabled").asBoolean())
        assertFalse(oidcOnlySettings.path("passkeyLoginEnabled").asBoolean())
        assertTrue(oidcOnlySettings.path("oidcLoginEnabled").asBoolean())

        // 即使关闭密码登录，管理态内注册 Passkey 的密码二次校验依然正常工作
        val passkeyReg = api.json(
            api.post(
                "/api/passkey/register/start",
                mapOf("password" to "e2e-password", "credentialName" to "e2e-pk"),
            ).expect(200)
        )
        assertTrue(passkeyReg.path("challenge").asText().isNotBlank())

        // 登出，验证本地密码和 Passkey 登录入口均被后端拦截
        api.delete("/api/token").expect(200)
        api.clearCookies()
        api.get("/api/system-config/normal").expect(401)

        val publicMethods = api.json(api.get("/api/auth/methods").expect(200))
        assertFalse(publicMethods.path("passwordEnabled").asBoolean())
        assertFalse(publicMethods.path("passkeyEnabled").asBoolean())
        assertTrue(publicMethods.path("oidcAvailable").asBoolean())
        assertEquals("Mock IdP", publicMethods.path("oidcDisplayName").asText())

        api.get("/api/token?password=${api.encode("e2e-password")}").expect(400)
        api.post("/api/passkey/authenticate/start").expect(400)

        // 未绑定 OIDC 身份必须被拒绝
        mock.setOidcUser(
            mapOf(
                "sub" to "stranger-sub",
                "email" to "stranger@example.com",
                "username" to "stranger",
                "name" to "Stranger",
                "clientSecret" to "xas-e2e-secret",
            )
        )
        val strangerStart = api.json(api.post("/api/oidc/login/start").expect(200))
        val strangerResult = completeOidcRedirectFlow(api, strangerStart.path("authorizationUrl").asText())
        assertEquals("/#/?oidcError=unbound", strangerResult)
        api.get("/api/system-config/normal").expect(401)

        // 已绑定身份正常登录
        mock.setOidcUser(
            mapOf(
                "sub" to "mock-oidc-admin",
                "email" to "admin@example.com",
                "username" to "mockadmin",
                "name" to "Mock Admin",
                "clientSecret" to "xas-e2e-secret",
            )
        )
        val loginStart = api.json(api.post("/api/oidc/login/start").expect(200))
        val loginResult = completeOidcRedirectFlow(api, loginStart.path("authorizationUrl").asText())
        assertEquals("/#/dashboard/schedule", loginResult)
        api.get("/api/system-config/normal").expect(200)

        // 验证防自锁：可以删掉备用绑定，但不能删掉最后一个有效绑定
        api.delete("/api/oidc/bindings/$backupId").expect(200)
        val remaining = api.json(api.get("/api/oidc/bindings").expect(200))
        assertEquals(1, remaining.size())
        assertTrue(remaining.first().path("lastUsedAt").asLong() > 0L)
        api.delete("/api/oidc/bindings/${remaining.first().path("id").asLong()}").expect(400)
    }

    private fun completeOidcRedirectFlow(api: ApiClient, authorizationUrl: String): String {
        val idpRedirect = api.getAbsolute(authorizationUrl).expect(302)
        val callbackLocation = idpRedirect.headers.firstValue("Location")
            .orElseThrow { AssertionError("OIDC IdP 未返回 Location 重定向头") }
        val callbackUri = URI.create(callbackLocation)
        val callbackPathWithQuery = callbackUri.rawPath + (callbackUri.rawQuery?.let { "?$it" } ?: "")
        val appRedirect = api.get(callbackPathWithQuery).expect(302)
        return appRedirect.headers.firstValue("Location")
            .orElseThrow { AssertionError("后端 OIDC 回调未返回 Location 重定向头") }
    }

    private fun assertCompletedDetailCount(api: ApiClient, historyId: Long, expected: Int) {
        val detailPage = api.json(
            api.get("/api/crontab/history/$historyId/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(expected, detailPage.path("totalRowCount").asInt())
        detailPage.path("rows").forEach { detail ->
            assertTrue(detail.path("downloadCompleted").asBoolean())
            assertTrue(detail.path("sha1Verified").asBoolean())
            assertTrue(detail.path("message").isMissingNode || detail.path("message").isNull)
        }
    }

    private fun findAssetId(api: ApiClient, albumId: Long, remoteKey: String): String {
        val assets = api.json(api.get("/api/asset/$albumId").expect(200))
        return assets.first { it.path("remoteKey").asText() == remoteKey }.path("id").asText()
    }

    private fun findAlbumId(albums: JsonNode, remoteKey: String): Long {
        return albums.firstOrNull { it.path("remoteKey").asText() == remoteKey }
            ?.path("id")
            ?.asLong()
            ?: error("未找到 remoteKey=$remoteKey 的相册，响应: $albums")
    }

    private fun awaitCompletedHistory(api: ApiClient, crontabId: Long, afterHistoryId: Long? = null): Long {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            val crontabs = api.json(api.get("/api/crontab").expect(200))
            val crontab = crontabs.firstOrNull { it.path("id").asLong() == crontabId }
            val history = crontab?.path("histories")?.firstOrNull {
                (afterHistoryId == null || it.path("id").asLong() > afterHistoryId) &&
                        it.path("endTime").asText().isNotBlank()
            }
            if (history != null) {
                return history.path("id").asLong()
            }
            Thread.sleep(100)
        }
        error("等待定时任务完成超时")
    }

    private fun deleteRecursively(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
