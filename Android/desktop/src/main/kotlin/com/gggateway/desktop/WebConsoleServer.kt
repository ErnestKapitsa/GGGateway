package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.LocalApiKey
import com.gggateway.gateway.LocalGateway
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.RecoveryCacheStore
import com.gggateway.gateway.RuntimeLogStore

import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface

class WebConsoleServer(
    private val uiPort: Int,
    private val state: GatewayState,
    private val gateway: LocalGateway,
    private val signer: DesktopChromeSigner,
    private val recoveryCache: RecoveryCacheStore,
    private val logs: RuntimeLogStore,
) : Closeable {
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private val indexHtml: String by lazy {
        javaClass.getResourceAsStream("/web/index.html")?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: "<h1>GGGateway PC Web Console</h1><p>index.html resource missing</p>"
    }

    @Synchronized
    fun start() {
        val bindHost = if (state.snapshot.config.allowLan) "0.0.0.0" else "127.0.0.1"
        val cfg = serverConfig {
            module {
                intercept(ApplicationCallPipeline.Call) {
                    handle(call)
                    finish()
                }
            }
        }
        server = embeddedServer(CIO, cfg) {
            connector {
                host = bindHost
                port = uiPort
            }
        }.start(wait = false)
        logs.log("WebUI", "网页控制台已监听 http://$bindHost:$uiPort")
    }

    @Synchronized
    fun restart() {
        close()
        start()
    }

    private suspend fun handle(call: ApplicationCall) {
        val path = call.request.path()
        val method = call.request.httpMethod
        try {
            when {
                method == HttpMethod.Get && (path == "/" || path == "/index.html") -> {
                    call.respondText(indexHtml, ContentType.Text.Html.withCharset(Charsets.UTF_8))
                }
                method == HttpMethod.Get && path == "/api/status" -> {
                    respondJson(call, buildStatusJson())
                }
                method == HttpMethod.Post && path == "/api/gateway/start" -> {
                    gateway.start()
                    respondJson(call, buildStatusJson())
                }
                method == HttpMethod.Post && path == "/api/gateway/stop" -> {
                    gateway.stop()
                    respondJson(call, buildStatusJson())
                }
                method == HttpMethod.Get && path == "/api/accounts" -> {
                    respondJson(call, buildAccountsJson())
                }
                method == HttpMethod.Post && path == "/api/accounts" -> {
                    val body = readJsonObject(call)
                    val label = body["label"].text?.trim().orEmpty().ifBlank { "账号 ${state.snapshot.accounts.size + 1}" }
                    val account = Account(label = label)
                    state.update { it.copy(accounts = it.accounts + account) }
                    logs.log("Account", "新增账号：$label")
                    respondJson(call, objectOf("id" to value(account.id), "accounts" to buildAccountsArray()))
                }
                method == HttpMethod.Post && path.matches(Regex("^/api/accounts/[^/]+/chrome-login/start$")) -> {
                    val id = path.split("/")[3]
                    signer.startInteractiveLogin(id)
                    respondJson(call, objectOf("ok" to value(true)))
                }
                method == HttpMethod.Post && path.matches(Regex("^/api/accounts/[^/]+/chrome-login/finish$")) -> {
                    val id = path.split("/")[3]
                    val account = signer.finishInteractiveLogin(id)
                    runCatching { gateway.upstream.refresh(account.id, allowDisabled = true) }
                    respondJson(call, objectOf("ok" to value(true), "accounts" to buildAccountsArray()))
                }
                method == HttpMethod.Post && path.matches(Regex("^/api/accounts/[^/]+/import-cookies$")) -> {
                    val id = path.split("/")[3]
                    val body = readJsonObject(call)
                    val raw = body["cookies"].text.orEmpty()
                    val account = signer.importCookies(id, raw)
                    runCatching { gateway.upstream.refresh(account.id, allowDisabled = true) }
                    respondJson(call, objectOf("ok" to value(true), "accounts" to buildAccountsArray()))
                }
                method == HttpMethod.Post && path.matches(Regex("^/api/accounts/[^/]+/toggle$")) -> {
                    val id = path.split("/")[3]
                    state.updateAccount(id) { it.copy(enabled = !it.enabled) }
                    respondJson(call, buildAccountsJson())
                }
                method == HttpMethod.Post && path.matches(Regex("^/api/accounts/[^/]+/refresh$")) -> {
                    val id = path.split("/")[3]
                    gateway.upstream.refresh(id, allowDisabled = true)
                    respondJson(call, buildAccountsJson())
                }
                method == HttpMethod.Delete && path.matches(Regex("^/api/accounts/[^/]+$")) -> {
                    val id = path.split("/")[3]
                    signer.invalidateAccount(id)
                    state.update { it.copy(accounts = it.accounts.filterNot { acc -> acc.id == id }) }
                    respondJson(call, buildAccountsJson())
                }
                method == HttpMethod.Get && path == "/api/recovery" -> {
                    respondJson(call, buildRecoveryJson())
                }
                method == HttpMethod.Post && path.matches(Regex("^/api/recovery/[^/]+/replay$")) -> {
                    val id = path.split("/")[3]
                    val armed = recoveryCache.togglePendingReplay(id)
                    respondJson(call, objectOf("armed" to value(armed), "recovery" to buildRecoveryJson()))
                }
                method == HttpMethod.Post && path.matches(Regex("^/api/recovery/[^/]+/lock$")) -> {
                    val id = path.split("/")[3]
                    recoveryCache.toggleLock(id)
                    respondJson(call, buildRecoveryJson())
                }
                method == HttpMethod.Delete && path.matches(Regex("^/api/recovery/[^/]+$")) -> {
                    val id = path.split("/")[3]
                    recoveryCache.delete(id)
                    respondJson(call, buildRecoveryJson())
                }
                method == HttpMethod.Post && path == "/api/recovery/clear-unlocked" -> {
                    recoveryCache.clearUnlocked()
                    respondJson(call, buildRecoveryJson())
                }
                method == HttpMethod.Post && path == "/api/settings" -> {
                    val body = readJsonObject(call)
                    val prevPort = state.snapshot.config.port
                    val prevLan = state.snapshot.config.allowLan
                    state.update { cur ->
                        val next = cur.config.copy(
                            port = body["port"].integer ?: cur.config.port,
                            allowLan = body["allowLan"].boolean ?: cur.config.allowLan,
                            apiKey = body["apiKey"].text ?: cur.config.apiKey,
                            keepOnDisconnect = body["keepOnDisconnect"].boolean ?: cur.config.keepOnDisconnect,
                            unwrapReplyToolCalls = body["unwrapReplyToolCalls"].boolean ?: cur.config.unwrapReplyToolCalls,
                        ).normalized()
                        cur.copy(config = next)
                    }
                    val nextCfg = state.snapshot.config
                    val lanChanged = nextCfg.allowLan != prevLan
                    if (gateway.phase.value == GatewayPhase.RUNNING && (nextCfg.port != prevPort || lanChanged)) {
                        gateway.stop()
                        gateway.start()
                    }
                    respondJson(call, buildStatusJson())
                    if (lanChanged) {
                        lifecycleScope.launch {
                            delay(250)
                            runCatching { restart() }
                                .onFailure { err -> logs.log("WebUI", "重启控制台监听失败：${err.message}", LogLevel.WARN) }
                        }
                    }
                }
                method == HttpMethod.Post && path == "/api/settings/reset-key" -> {
                    state.update { cur -> cur.copy(config = cur.config.copy(apiKey = LocalApiKey.generate()).normalized()) }
                    respondJson(call, buildStatusJson())
                }
                method == HttpMethod.Get && path == "/api/logs" -> {
                    val items = logs.latest.value.takeLast(150).reversed().map { entry ->
                        objectOf(
                            "id" to value(entry.id),
                            "time" to value(entry.timestamp),
                            "level" to value(entry.level.name),
                            "category" to value(entry.category),
                            "message" to value(entry.message),
                        )
                    }
                    respondJson(call, objectOf("logs" to JsonArray(items)))
                }
                else -> {
                    call.respondText("Not Found", status = HttpStatusCode.NotFound)
                }
            }
        } catch (error: Throwable) {
            logs.log("WebUI", "请求 $method $path 失败：${error.message}", LogLevel.WARN)
            respondJson(
                call,
                objectOf("error" to value(error.message ?: error.javaClass.simpleName)),
                status = HttpStatusCode.BadRequest,
            )
        }
    }

    private fun buildStatusJson(): JsonObject {
        val cfg = state.snapshot.config
        val port = gateway.boundPort ?: cfg.port
        val chrome = ChromeLocator.findExecutable()?.absolutePath.orEmpty()
        val lanIps = detectLanIps()
        return objectOf(
            "phase" to value(gateway.phase.value.name),
            "port" to value(port),
            "uiPort" to value(uiPort),
            "allowLan" to value(cfg.allowLan),
            "lanIps" to JsonArray(lanIps.mapNotNull(::value)),
            "apiKey" to value(cfg.apiKey),
            "openaiBaseUrl" to value("http://127.0.0.1:$port/v1"),
            "geminiBaseUrl" to value("http://127.0.0.1:$port"),
            "keepOnDisconnect" to value(cfg.keepOnDisconnect),
            "unwrapReplyToolCalls" to value(cfg.unwrapReplyToolCalls),
            "chromeDetected" to value(chrome.isNotEmpty()),
            "chromePath" to value(chrome),
            "accountCount" to value(state.snapshot.accounts.size),
            "availableAccountCount" to value(state.snapshot.accounts.count { it.available }),
            "regionPause" to value(state.snapshot.regionPause),
        )
    }

    private fun detectLanIps(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
            .map { it.hostAddress }
            .distinct()
    }.getOrDefault(emptyList())

    private fun buildAccountsArray(): JsonArray = JsonArray(
        state.snapshot.accounts.map { acc ->
            objectOf(
                "id" to value(acc.id),
                "label" to value(acc.label),
                "email" to value(acc.email),
                "enabled" to value(acc.enabled),
                "signedIn" to value(acc.signedIn),
                "tier" to value(acc.tier.label),
                "available" to value(acc.available),
                "loginRequired" to value(acc.loginRequired),
                "verification" to value(acc.verification),
                "successes" to value(acc.successes),
                "failures" to value(acc.failures),
                "cookieCount" to value(acc.storedCookies.size),
                "chromeLoginActive" to value(signer.hasActiveLogin(acc.id)),
            )
        },
    )

    private fun buildAccountsJson(): JsonObject = objectOf("accounts" to buildAccountsArray())

    private fun buildRecoveryJson(): JsonObject {
        val pendingId = recoveryCache.pendingReplayId.value
        val items = recoveryCache.entries.value.map { entry ->
            objectOf(
                "id" to value(entry.id),
                "createdAt" to value(entry.createdAt),
                "updatedAt" to value(entry.updatedAt),
                "model" to value(entry.model),
                "accountLabel" to value(entry.accountLabel),
                "status" to value(entry.status.name),
                "statusLabel" to value(entry.status.label),
                "disconnected" to value(entry.disconnected),
                "content" to value(entry.content),
                "reasoning" to value(entry.reasoning),
                "contentLength" to value(entry.contentLength),
                "reasoningLength" to value(entry.reasoningLength),
                "errorMessage" to value(entry.errorMessage),
                "locked" to value(entry.locked),
                "armed" to value(pendingId == entry.id),
            )
        }
        return objectOf("pendingReplayId" to value(pendingId), "entries" to JsonArray(items))
    }

    private suspend fun readJsonObject(call: ApplicationCall): JsonObject {
        val text = call.receiveText().trim()
        if (text.isEmpty()) return JsonObject(emptyMap())
        return parseDesktopJson(text) as? JsonObject ?: JsonObject(emptyMap())
    }

    private suspend fun respondJson(call: ApplicationCall, json: JsonObject, status: HttpStatusCode = HttpStatusCode.OK) {
        call.respondText(json.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8), status)
    }

    override fun close() {
        runCatching { server?.stop(500, 1500) }
        server = null
    }
}
