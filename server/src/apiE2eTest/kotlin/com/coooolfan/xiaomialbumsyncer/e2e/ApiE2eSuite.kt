package com.coooolfan.xiaomialbumsyncer.e2e

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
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
        api.get("/api/logs").expect(401)
        api.post("/api/system-config", mapOf("password" to "e2e-password")).expect(200)
        api.get("/api/token?password=${api.encode("wrong-password")}").expect(401)
        api.get("/api/token?password=${api.encode("e2e-password")}").expect(200)

        val logs = api.json(api.get("/api/logs?level=INFO&source=TaskScheduler&q=${api.encode("载入定时任务")}&limit=1").expect(200))
        assertEquals(1, logs.path("entries").size())
        assertEquals("TaskScheduler", logs.path("entries").first().path("source").asText())
        assertTrue(logs.path("sources").any { it.asText() == "TaskScheduler" })
        val emptyLogs = api.json(api.get("/api/logs?q=missing-log-e2e").expect(200))
        assertTrue(emptyLogs.path("entries").isEmpty)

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
        val accountId = account.path("id").asLong()
        val accountList = api.json(api.get("/api/account").expect(200))
        assertFalse(accountList.toString().contains("mock-pass-token"))
        assertFalse(accountList.toString().contains("credentials"))
        api.put(
            "/api/account/$accountId",
            mapOf(
                "nickname" to "Mock Xiaomi Updated",
                "passToken" to "mock-pass-token",
                "userId" to "mock-user",
            )
        ).expect(200)

        val renamed = api.json(api.put("/api/account/$accountId", mapOf("nickname" to "Xiaomi Screenshots")).expect(200))
        assertEquals("Xiaomi Screenshots", renamed.path("nickname").asText())
        assertEquals("mock-user", renamed.path("userId").asText())
        assertFalse(renamed.has("credentials"))
        api.put("/api/account/$accountId", mapOf("nickname" to "Other", "userId" to "other-user")).expect(400)

        val albums = api.json(api.get("/api/album/latest/$accountId").expect(200))
        assertEquals(3, albums.size())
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
        assertTrue(mock.routeCount("/gallery/storage") >= 1)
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

        // Mirror fixtures advance the account-wide cursor used by the incremental and push scenarios.
        executeMirrorWorkflow(api, mock, workDir, accountId, config)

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
        val verified = api.json(
            api.post("/api/icloud/$accountId/verify", mapOf("code" to "123456")).expect(200)
        )
        assertEquals("READY", verified.path("state").asText())
        assertEquals("com", api.json(api.get("/api/icloud/$accountId/status").expect(200)).path("domain").asText())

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

    private fun executeMirrorWorkflow(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        accountId: Long,
        baseConfig: Map<String, Any?>,
    ) {
        val target = workDir.resolve("mirror-downloads")
        val remoteAlbumId = 29
        val photo = mapOf(
            "id" to 179,
            "type" to "image",
            "fileName" to "mirror-preview.jpg",
            "dateTaken" to 1714651200000L,
            "size" to mock.mediaBytes.size,
            "sha1Mode" to "exact",
            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
        )
        fun mutate(op: String, fields: Map<String, Any>) = mock.mutate(
            mapOf("operations" to listOf(mapOf("op" to op, "userId" to "mock-user", "albumId" to remoteAlbumId) + fields))
        )
        mutate("createAlbum", mapOf("album" to mapOf(
            "albumId" to remoteAlbumId,
            "name" to "Mirror E2E",
            "albumFullCount" to 0,
        )))
        val unrelatedAlbumId = 30
        mock.mutate(mapOf("operations" to listOf(mapOf(
            "op" to "createAlbum",
            "userId" to "mock-user",
            "album" to mapOf("albumId" to unrelatedAlbumId, "name" to "Unselected album", "albumFullCount" to -1),
        ))))
        mutate("addAssets", mapOf("assets" to listOf(photo)))
        val albums = api.json(api.get("/api/album/latest/$accountId").expect(200))
        val albumId = findAlbumId(albums, remoteAlbumId.toString())

        val config = baseConfig + mapOf("targetPath" to target.toString(), "notify" to false)
        val task = api.json(api.post("/api/crontab", mapOf(
            "name" to "Xiaomi mirror E2E",
            "description" to "Mirror preview, quarantine and restore",
            "enabled" to false,
            "syncMode" to "MIRROR_PREVIEW",
            "config" to config,
            "accountId" to accountId,
            "albumIds" to listOf(albumId),
        )).expect(200))
        val taskId = task.path("id").asLong()
        fun execute(after: Long? = null): Long {
            api.post("/api/crontab/$taskId/executions").expect(200)
            return awaitCompletedHistory(api, taskId, after)
        }

        val firstHistory = execute()
        val root = target.resolve("xas-mirror-$taskId")
        val photos = root.resolve("photos/$albumId")
        val live = Files.list(photos).use { entries ->
            entries.filter { it.fileName.toString().endsWith("_mirror-preview.jpg") }.findFirst().orElseThrow()
        }
        val quarantined = root.resolve(".quarantine/$albumId").resolve(live.fileName)
        val unmanaged = photos.resolve("interleaved-local-file.jpg")
        Files.writeString(unmanaged, "local")

        mutate("deleteAssets", mapOf("ids" to listOf(179)))
        val previewHistory = execute(firstHistory)
        assertTrue(Files.readString(root.resolve("mirror-status.txt")).contains("quarantine "))
        assertTrue(Files.isRegularFile(live))
        assertFalse(Files.exists(quarantined))

        api.put("/api/crontab/$taskId", mapOf("syncMode" to "MIRROR")).expect(200)
        val mirrorHistory = execute(previewHistory)
        assertFalse(Files.exists(live))
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(quarantined))
        assertEquals("local", Files.readString(unmanaged))

        val downloads = mock.routeCount("/mock/download/179")
        mutate("restoreAssets", mapOf("assets" to listOf(photo)))
        execute(mirrorHistory)
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(live))
        assertFalse(Files.exists(quarantined))
        assertEquals(downloads, mock.routeCount("/mock/download/179"))
        api.delete("/api/crontab/$taskId").expect(200)
        mutate("deleteAlbum", emptyMap())
        mock.mutate(mapOf("operations" to listOf(mapOf(
            "op" to "deleteAlbum", "userId" to "mock-user", "albumId" to unrelatedAlbumId,
        ))))

        executeMirrorHighSnapshotRegressionWorkflow(api, mock, workDir, accountId, baseConfig)
        executeMirrorAlbumTreeWorkflow(api, mock, workDir, accountId, baseConfig)
    }

    /**
     * 复现小米云删除后 /gallery/album/full 的 totalImageCount 滞后高于实际清单的场景（56 -> 51，totalImageCount=55），
     * 验证计数冲突时的二次只读核对、预演候选、正式隔离、云端恢复，以及不一致/缺页时阻止隔离。
     */
    private fun executeMirrorHighSnapshotRegressionWorkflow(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        accountId: Long,
        baseConfig: Map<String, Any?>,
    ) {
        val target = workDir.resolve("mirror-high-snapshot")
        val remoteAlbumId = 31
        val initialSpecs = (5001L..5056L).map { id ->
            mapOf(
                "id" to id,
                "type" to "image",
                "fileName" to "shot_$id.jpg",
                "dateTaken" to 1714651200000L + (id - 5000L) * 1000L,
                "size" to mock.mediaBytes.size,
                "sha1Mode" to "exact",
                "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
            )
        }
        fun mutate(op: String, fields: Map<String, Any>) = mock.mutate(
            mapOf("operations" to listOf(mapOf("op" to op, "userId" to "mock-user", "albumId" to remoteAlbumId) + fields))
        )

        val emptyRemoteAlbumId = 32
        mock.mutate(mapOf("operations" to listOf(mapOf(
            "op" to "createAlbum",
            "userId" to "mock-user",
            "album" to mapOf(
                "albumId" to emptyRemoteAlbumId,
                "name" to "Empty ScreenRecorder E2E",
                "omitEmptyGalleryFields" to true,
            ),
        ))))
        mutate("createAlbum", mapOf("album" to mapOf("albumId" to remoteAlbumId, "name" to "Screenshots Mirror E2E")))
        mutate("addAssets", mapOf("assets" to initialSpecs))

        val albums = api.json(api.get("/api/album/latest/$accountId").expect(200))
        val emptyAlbumId = findAlbumId(albums, emptyRemoteAlbumId.toString())
        val albumId = findAlbumId(albums, remoteAlbumId.toString())
        val config = baseConfig + mapOf("targetPath" to target.toString(), "notify" to false)
        val task = api.json(api.post("/api/crontab", mapOf(
            "name" to "Xiaomi mirror high-snapshot regression",
            "description" to "mediaCount=51, totalImageCount=55 regression",
            "enabled" to false,
            "syncMode" to "MIRROR_PREVIEW",
            "config" to config,
            "accountId" to accountId,
            "albumIds" to listOf(emptyAlbumId, albumId),
        )).expect(200))
        val taskId = task.path("id").asLong()

        fun execute(after: Long? = null): Long {
            api.post("/api/crontab/$taskId/executions").expect(200)
            return awaitCompletedHistory(api, taskId, after)
        }

        val baselineHistory = execute()
        val baselineDetails = api.json(
            api.get("/api/crontab/history/$baselineHistory/details?pageIndex=0&pageSize=100").expect(200)
        )
        assertEquals(56, baselineDetails.path("totalRowCount").asInt())

        val root = target.resolve("xas-mirror-$taskId")
        val photos = root.resolve("photos/$albumId")
        val quarantineDir = root.resolve(".quarantine/$albumId")
        val liveFiles = (5001L..5056L).associateWith { remoteId ->
            Files.list(photos).use { entries ->
                entries.filter { it.fileName.toString().endsWith("_shot_$remoteId.jpg") }.findFirst().orElseThrow()
            }
        }
        val quarantinedFiles = liveFiles.mapValues { (_, path) -> quarantineDir.resolve(path.fileName) }
        val unmanaged = photos.resolve("interleaved-local-file.jpg")
        Files.writeString(unmanaged, "local")

        val deletedIds = listOf(5052L, 5053L, 5054L, 5055L, 5056L)
        val deletedSpecs = initialSpecs.filter { (it["id"] as Long) in deletedIds }
        val keptIds = (5001L..5051L).toList()

        mock.mutate(mapOf("operations" to listOf(
            mapOf("op" to "deleteAssets", "userId" to "mock-user", "albumId" to remoteAlbumId, "ids" to deletedIds),
            mapOf(
                "op" to "updateAlbum",
                "userId" to "mock-user",
                "albumId" to remoteAlbumId,
                "album" to mapOf("albumId" to remoteAlbumId, "name" to "Screenshots Mirror E2E", "albumFullCount" to 55),
            ),
        )))

        // 1. 预演：0 新下载，触发二次只读核对，准确列出 5 个隔离候选并写入执行明细，本地 56 项文件全部保持原位
        val galleriesBeforePreview = mock.routeCount("/gallery/user/galleries")
        val previewHistory = execute(baselineHistory)
        val previewDetails = api.json(
            api.get("/api/crontab/history/$previewHistory/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(5, previewDetails.path("totalRowCount").asInt())
        previewDetails.path("rows").forEach { row ->
            assertFalse(row.path("downloadCompleted").asBoolean())
            assertTrue(row.path("message").asText().startsWith("[MIRROR:PREVIEW_QUARANTINE]"), row.toString())
            assertTrue(row.path("asset").path("fileName").asText().startsWith("shot_505"), row.toString())
        }
        val previewGroup = api.json(api.get("/api/crontab/$taskId/histories?pageIndex=0&pageSize=10").expect(200))
            .path("rows").first { it.path("historyId").asLong() == previewHistory }
        assertEquals(0L, previewGroup.path("downloadCount").asLong())
        assertEquals(5L, previewGroup.path("mirrorPreviewCount").asLong())
        assertTrue(mock.routeCount("/gallery/user/galleries") >= galleriesBeforePreview + 3, "空相册与计数冲突相册均应执行只读枚举")
        val statusText = Files.readString(root.resolve("mirror-status.txt"))
        assertTrue(statusText.contains("mode=preview"), statusText)
        deletedIds.forEach { id ->
            val rel = Path.of(albumId.toString()).resolve(liveFiles.getValue(id).fileName).toString()
            assertTrue(statusText.contains("quarantine $rel"), "预演清单缺少 $rel: $statusText")
        }
        keptIds.forEach { id ->
            val rel = Path.of(albumId.toString()).resolve(liveFiles.getValue(id).fileName).toString()
            assertFalse(statusText.contains("quarantine $rel"), "保留资产不应出现在隔离清单中: $rel")
        }
        liveFiles.values.forEach { assertTrue(Files.isRegularFile(it)) }
        quarantinedFiles.values.forEach { assertFalse(Files.exists(it)) }

        // 2. 正式镜像：0 新下载，恰好移动 5 个已删除副本到 .quarantine 并写入隔离明细，其余 51 项与本地未托管文件不动
        api.put("/api/crontab/$taskId", mapOf("syncMode" to "MIRROR")).expect(200)
        val mirrorHistory = execute(previewHistory)
        val mirrorDetails = api.json(
            api.get("/api/crontab/history/$mirrorHistory/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(5, mirrorDetails.path("totalRowCount").asInt())
        mirrorDetails.path("rows").forEach { row ->
            assertFalse(row.path("downloadCompleted").asBoolean())
            assertTrue(row.path("message").asText().startsWith("[MIRROR:QUARANTINE]"), row.toString())
        }
        val mirrorGroup = api.json(api.get("/api/crontab/$taskId/histories?pageIndex=0&pageSize=10").expect(200))
            .path("rows").first { it.path("historyId").asLong() == mirrorHistory }
        assertEquals(0L, mirrorGroup.path("downloadCount").asLong())
        assertEquals(5L, mirrorGroup.path("mirrorQuarantinedCount").asLong())
        deletedIds.forEach { id ->
            assertFalse(Files.exists(liveFiles.getValue(id)), "已删文件应移出 photos: $id")
            assertArrayEquals(mock.mediaBytes, Files.readAllBytes(quarantinedFiles.getValue(id)))
        }
        keptIds.forEach { id -> assertTrue(Files.isRegularFile(liveFiles.getValue(id))) }
        assertEquals("local", Files.readString(unmanaged))

        // 3. 云端恢复后（即使快照计数仍停留在 55），从 .quarantine 本地恢复且不重复下载，并记录恢复明细
        val ossBeforeRestore = mock.routePrefixCount("/mock/oss/5052")
        mutate("restoreAssets", mapOf("assets" to deletedSpecs))
        val restoreHistory = execute(mirrorHistory)
        val restoreDetails = api.json(
            api.get("/api/crontab/history/$restoreHistory/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(5, restoreDetails.path("totalRowCount").asInt())
        restoreDetails.path("rows").forEach { row ->
            assertFalse(row.path("downloadCompleted").asBoolean())
            assertTrue(row.path("message").asText().startsWith("[MIRROR:RESTORE]"), row.toString())
        }
        val restoreGroup = api.json(api.get("/api/crontab/$taskId/histories?pageIndex=0&pageSize=10").expect(200))
            .path("rows").first { it.path("historyId").asLong() == restoreHistory }
        assertEquals(0L, restoreGroup.path("downloadCount").asLong())
        assertEquals(5L, restoreGroup.path("mirrorRestoredCount").asLong())
        liveFiles.values.forEach { assertArrayEquals(mock.mediaBytes, Files.readAllBytes(it)) }
        quarantinedFiles.values.forEach { assertFalse(Files.exists(it)) }
        assertEquals(ossBeforeRestore, mock.routePrefixCount("/mock/oss/5052"))

        // 4. 两轮集合不一致（首轮缺 5051，二轮缺 5052）：任务中止，56 个本地文件全部保持原位
        mock.mutate(mapOf("operations" to listOf(
            mapOf("op" to "deleteAssets", "userId" to "mock-user", "albumId" to remoteAlbumId, "ids" to listOf(5053L, 5054L, 5055L, 5056L)),
            mapOf(
                "op" to "updateAlbum",
                "userId" to "mock-user",
                "albumId" to remoteAlbumId,
                "album" to mapOf(
                    "albumId" to remoteAlbumId,
                    "name" to "Screenshots Mirror E2E",
                    "mediaCount" to 51,
                    "albumFullCount" to 55,
                ),
            ),
            mapOf(
                "op" to "setGalleryScans",
                "userId" to "mock-user",
                "albumId" to remoteAlbumId,
                "scans" to listOf(
                    mapOf("omitIds" to listOf(5051L)),
                    mapOf("omitIds" to listOf(5052L)),
                ),
            ),
        )))
        api.post("/api/crontab/$taskId/executions").expect(200)
        val inconsistentHistory = awaitAbortedHistory(api, taskId, restoreHistory)
        liveFiles.values.forEach { assertTrue(Files.isRegularFile(it)) }
        quarantinedFiles.values.forEach { assertFalse(Files.exists(it)) }

        // 5. 清单不完整（mediaCount=51 但只返回 50 项）：任务中止，已有文件保持原位
        mutate("setGalleryScans", mapOf("scans" to listOf(mapOf("omitIds" to listOf(5050L, 5051L)))))
        api.post("/api/crontab/$taskId/executions").expect(200)
        val incompleteHistory = awaitAbortedHistory(api, taskId, inconsistentHistory)
        liveFiles.values.forEach { assertTrue(Files.isRegularFile(it)) }
        quarantinedFiles.values.forEach { assertFalse(Files.exists(it)) }
        assertEquals("local", Files.readString(unmanaged))

        // 5b. 非空相册（mediaCount=51）返回空 data {}：任务中止，已有文件保持原位
        mutate("setGalleryScans", mapOf("scans" to listOf(mapOf("returnEmptyData" to true))))
        api.post("/api/crontab/$taskId/executions").expect(200)
        val emptyDataAbortHistory = awaitAbortedHistory(api, taskId, incompleteHistory)
        liveFiles.values.forEach { assertTrue(Files.isRegularFile(it)) }
        quarantinedFiles.values.forEach { assertFalse(Files.exists(it)) }

        val logDeadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        var failureLog: JsonNode? = null
        while (failureLog == null && System.nanoTime() < logDeadline) {
            val logs = api.json(api.get("/api/logs?level=ERROR&source=TaskScheduler&q=${api.encode("分页")}").expect(200))
            failureLog = logs.path("entries").firstOrNull {
                it.path("message").asText().contains("Screenshots Mirror E2E")
            }
            if (failureLog == null) Thread.sleep(100)
        }
        assertTrue(failureLog?.path("stackTrace")?.asText()?.contains("scanMirrorAlbum") == true)
        assertEquals("local", Files.readString(unmanaged))

        // 6. 隔离满 30 天自动清理策略：开启 30 天清理，回拨 5056 隔离时间至 31 天前，验证预览仅预告、正式模式清理
        mock.mutate(mapOf("operations" to listOf(
            mapOf("op" to "setGalleryScans", "userId" to "mock-user", "albumId" to remoteAlbumId, "scans" to emptyList<Any>()),
            mapOf(
                "op" to "updateAlbum",
                "userId" to "mock-user",
                "albumId" to remoteAlbumId,
                "album" to mapOf(
                    "albumId" to remoteAlbumId,
                    "name" to "Screenshots Mirror E2E",
                    "mediaCount" to 52,
                    "albumFullCount" to 52,
                ),
            ),
        )))
        api.put(
            "/api/crontab/$taskId",
            mapOf("syncMode" to "MIRROR", "config" to (config + mapOf("quarantineAutoCleanDays" to 30))),
        ).expect(200)
        val quarantinedAgainHistory = execute(emptyDataAbortHistory)
        val indexFile = root.resolve(".quarantine-index.txt")
        assertTrue(Files.isRegularFile(indexFile))
        val file5056Name = liveFiles.getValue(5056L).fileName.toString()
        val agedTimestamp = Instant.now().minus(Duration.ofDays(31)).toString()
        val updatedIndex = Files.readAllLines(indexFile).joinToString(System.lineSeparator()) { line ->
            if (line.endsWith("/$file5056Name")) {
                "$agedTimestamp\t${line.substringAfter('\t')}"
            } else {
                line
            }
        } + System.lineSeparator()
        Files.writeString(indexFile, updatedIndex)

        api.put("/api/crontab/$taskId", mapOf("syncMode" to "MIRROR_PREVIEW")).expect(200)
        val purgePreviewHistory = execute(quarantinedAgainHistory)
        val purgePreviewDetails = api.json(
            api.get("/api/crontab/history/$purgePreviewHistory/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(1, purgePreviewDetails.path("totalRowCount").asInt())
        assertTrue(
            purgePreviewDetails.path("rows").first().path("message").asText().startsWith("[MIRROR:PREVIEW_PURGE]"),
        )
        assertTrue(Files.isRegularFile(quarantinedFiles.getValue(5056L)))

        api.put("/api/crontab/$taskId", mapOf("syncMode" to "MIRROR")).expect(200)
        val purgeHistory = execute(purgePreviewHistory)
        val purgeDetails = api.json(
            api.get("/api/crontab/history/$purgeHistory/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(1, purgeDetails.path("totalRowCount").asInt())
        assertTrue(purgeDetails.path("rows").first().path("message").asText().startsWith("[MIRROR:PURGE]"))
        val purgeGroup = api.json(api.get("/api/crontab/$taskId/histories?pageIndex=0&pageSize=10").expect(200))
            .path("rows").first { it.path("historyId").asLong() == purgeHistory }
        assertEquals(0L, purgeGroup.path("downloadCount").asLong())
        assertEquals(1L, purgeGroup.path("mirrorPurgedCount").asLong())
        assertFalse(Files.exists(quarantinedFiles.getValue(5056L)))
        assertTrue(Files.isRegularFile(quarantinedFiles.getValue(5053L)))

        // 两个计数均偏低时，仍可下载新文件，但遗漏的云端文件不能被隔离。
        val newAsset = initialSpecs.last() + mapOf("id" to 5057L, "fileName" to "shot_5057.jpg")
        mutate("addAssets", mapOf("assets" to listOf(newAsset)))
        mutate("updateAlbum", mapOf("album" to mapOf(
            "albumId" to remoteAlbumId, "name" to "Screenshots Mirror E2E",
            "mediaCount" to 40, "albumFullCount" to 39,
        )))
        mutate("setGalleryScans", mapOf("scans" to listOf(mapOf("omitIds" to listOf(5052L)))))
        val downloadOnlyHistory = execute(purgeHistory)
        val downloadOnlyDetails = api.json(
            api.get("/api/crontab/history/$downloadOnlyHistory/details?pageIndex=0&pageSize=10").expect(200)
        )
        assertEquals(1, downloadOnlyDetails.path("totalRowCount").asInt())
        val newDownload = downloadOnlyDetails.path("rows").first()
        assertTrue(newDownload.path("downloadCompleted").asBoolean(), newDownload.toString())
        assertEquals("shot_5057.jpg", newDownload.path("asset").path("fileName").asText())
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(Path.of(newDownload.path("filePath").asText())))
        assertTrue(Files.isRegularFile(liveFiles.getValue(5052L)))
        assertFalse(Files.exists(quarantinedFiles.getValue(5052L)))

        // 计数重新与清单一致后，实际从云端删除的文件恢复正常隔离。
        mutate("setGalleryScans", mapOf("scans" to emptyList<Any>()))
        mutate("deleteAssets", mapOf("ids" to listOf(5052L)))
        mutate("updateAlbum", mapOf("album" to mapOf(
            "albumId" to remoteAlbumId, "name" to "Screenshots Mirror E2E",
            "mediaCount" to 52, "albumFullCount" to 52,
        )))
        execute(downloadOnlyHistory)
        assertFalse(Files.exists(liveFiles.getValue(5052L)))
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(quarantinedFiles.getValue(5052L)))

        api.delete("/api/crontab/$taskId").expect(200)
        mutate("deleteAlbum", emptyMap())
        mock.mutate(mapOf("operations" to listOf(mapOf(
            "op" to "deleteAlbum", "userId" to "mock-user", "albumId" to emptyRemoteAlbumId,
        ))))
    }

    /**
     * 验证开启 mirrorUseAlbumTree 后：
     * 1. 按 <targetPath>/<相册名>/<文件名> 存放，自动接管已有老文件免重复下载，不生成 xas-mirror-*；
     * 2. 同相册重名文件自动追加 __<assetId> 消歧且不误删未托管文件；
     * 3. 隔离与状态文件统一收进 .quarantine，云端恢复时从隔离区本地还原。
     */
    private fun executeMirrorAlbumTreeWorkflow(
        api: ApiClient,
        mock: MockXiaomiApiServer,
        workDir: Path,
        accountId: Long,
        baseConfig: Map<String, Any?>,
    ) {
        val target = workDir.resolve("mirror-album-tree")
        val remoteAlbumId = 33
        val existingSpec = mapOf(
            "id" to 6001L,
            "type" to "image",
            "fileName" to "existing.jpg",
            "dateTaken" to 1714651200000L,
            "size" to mock.mediaBytes.size,
            "sha1Mode" to "exact",
            "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
        )
        val specs = listOf(
            existingSpec,
            mapOf(
                "id" to 6002L,
                "type" to "image",
                "fileName" to "dup.jpg",
                "dateTaken" to 1714651202000L,
                "size" to mock.mediaBytes.size,
                "sha1Mode" to "exact",
                "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
            ),
            mapOf(
                "id" to 6003L,
                "type" to "image",
                "fileName" to "dup.jpg",
                "dateTaken" to 1714651201000L,
                "size" to mock.mediaBytes.size,
                "sha1Mode" to "exact",
                "contentPattern" to "xiaomi-album-syncer-api-e2e\n",
            ),
        )
        fun mutate(op: String, fields: Map<String, Any>) = mock.mutate(
            mapOf("operations" to listOf(mapOf("op" to op, "userId" to "mock-user", "albumId" to remoteAlbumId) + fields))
        )

        mutate("createAlbum", mapOf("album" to mapOf("albumId" to remoteAlbumId, "name" to "Camera AlbumTree E2E")))
        mutate("addAssets", mapOf("assets" to specs))

        val albumFolder = target.resolve("Camera AlbumTree E2E")
        Files.createDirectories(albumFolder)
        val existingFile = albumFolder.resolve("existing.jpg")
        Files.write(existingFile, mock.mediaBytes)
        val unmanagedFile = albumFolder.resolve("manual.jpg")
        Files.writeString(unmanagedFile, "manual")

        val albums = api.json(api.get("/api/album/latest/$accountId").expect(200))
        val albumId = findAlbumId(albums, remoteAlbumId.toString())
        val config = baseConfig + mapOf(
            "targetPath" to target.toString(),
            "notify" to false,
            "mirrorUseAlbumTree" to true,
            "quarantineAutoCleanDays" to 30,
        )
        val task = api.json(api.post("/api/crontab", mapOf(
            "name" to "Xiaomi mirror album-tree E2E",
            "description" to "Standard album-tree mirror layout",
            "enabled" to false,
            "syncMode" to "MIRROR",
            "config" to config,
            "accountId" to accountId,
            "albumIds" to listOf(albumId),
        )).expect(200))
        val taskId = task.path("id").asLong()
        fun execute(after: Long? = null): Long {
            api.post("/api/crontab/$taskId/executions").expect(200)
            return awaitCompletedHistory(api, taskId, after)
        }

        val baselineHistory = execute()
        assertEquals(0L, mock.routeCount("/mock/download/6001"))
        assertFalse(Files.exists(target.resolve("xas-mirror-$taskId")))
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(existingFile))
        val dupPrimary = albumFolder.resolve("dup.jpg")
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(dupPrimary))
        val dupSecondary = Files.list(albumFolder).use { entries ->
            entries.filter {
                val name = it.fileName.toString()
                name.startsWith("dup__") && name.endsWith(".jpg")
            }.findFirst().orElseThrow()
        }
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(dupSecondary))
        assertTrue(Files.isRegularFile(target.resolve(".quarantine/mirror-status.txt")))
        assertFalse(Files.exists(target.resolve("mirror-status.txt")))

        // 删除已接管的老文件 6001 与重名组第一个 6002
        mutate("deleteAssets", mapOf("ids" to listOf(6001L, 6002L)))
        val quarantineHistory = execute(baselineHistory)
        assertFalse(Files.exists(existingFile))
        assertFalse(Files.exists(dupPrimary))
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(target.resolve(".quarantine/Camera AlbumTree E2E/existing.jpg")))
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(target.resolve(".quarantine/Camera AlbumTree E2E/dup.jpg")))
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(dupSecondary))
        assertEquals("manual", Files.readString(unmanagedFile))

        // 恢复 6001 后从 .quarantine 本地还原且不重新下载
        mutate("restoreAssets", mapOf("assets" to listOf(existingSpec)))
        execute(quarantineHistory)
        assertEquals(0L, mock.routeCount("/mock/download/6001"))
        assertArrayEquals(mock.mediaBytes, Files.readAllBytes(existingFile))
        assertFalse(Files.exists(target.resolve(".quarantine/Camera AlbumTree E2E/existing.jpg")))

        api.delete("/api/crontab/$taskId").expect(200)
        mutate("deleteAlbum", emptyMap())
    }

    private fun awaitAbortedHistory(api: ApiClient, crontabId: Long, afterHistoryId: Long): Long {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        var abortedHistoryId: Long? = null
        while (System.nanoTime() < deadline) {
            val crontabs = api.json(api.get("/api/crontab").expect(200))
            val crontab = crontabs.firstOrNull { it.path("id").asLong() == crontabId }
            val history = crontab?.path("histories")?.firstOrNull { it.path("id").asLong() > afterHistoryId }
            val current = api.json(api.post("/api/crontab/$crontabId/current").expect(200))
            val ts = current.path("ts")
            val stopped = ts.isMissingNode || ts.isNull || ts.asText().isBlank()
            if (history != null && stopped) {
                abortedHistoryId = history.path("id").asLong()
                val endTime = history.path("endTime")
                assertTrue(
                    endTime.isMissingNode || endTime.isNull || endTime.asText().isBlank(),
                    "异常中止的任务不应写入 endTime: $history",
                )
                break
            }
            Thread.sleep(100)
        }
        return abortedHistoryId ?: error("等待定时任务异常中止超时")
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
