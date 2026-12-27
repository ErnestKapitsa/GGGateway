package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.CaptureCategory
import com.gggateway.gateway.CapturedTraffic
import com.gggateway.gateway.CloudflareTunnelClient
import com.gggateway.gateway.CloudflareTunnelToken
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.LocalApiKey
import com.gggateway.gateway.LocalGateway
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.RawTrafficStore
import com.gggateway.gateway.RecoveryCacheStore
import com.gggateway.gateway.RuntimeLogStore

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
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
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.io.StringWriter
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale

internal data class NetworkEndpoint(
    val ip: String,
    val ifaceName: String,
    val displayName: String,
    val group: String, // "lan" or "hotspot"
)

internal object NetworkAddressClassifier {
    private val hotspotNameKeywords = listOf(
        "wi-fi direct virtual",
        "wifi direct virtual",
        "microsoft hosted network",
        "local area connection*",
        "本地连接*",
        "mobile hotspot",
        "ap0",
        "softap",
    )

    private val virtualAdapterKeywords = listOf(
        "vmware",
        "vmnet",
        "virtualbox",
        "vbox",
        "hyper-v",
        "vethernet",
        "wsl",
        "docker",
        "podman",
        "kube",
        "veth",
        "br-",
        "tailscale",
        "wireguard",
        "zerotier",
        "clash",
        "mihomo",
        "sing-box",
        "singbox",
        "v2ray",
        "xray",
        "nekobox",
        "flclash",
        "shadowsocks",
        "surge",
        "loon",
        "wintun",
        "utun",
        "tun",
        "tap",
        "npcap",
        "loopback",
        "pseudo",
        "teredo",
        "isatap",
        "bluetooth",
        "蓝牙",
        "hamachi",
        "radmin",
        "openvpn",
        "nordlynx",
        "warp",
        "cloudflare",
        "meta",
        "vpn",
        "virtual",
        "wan miniport",
        "kernel debug",
    )

    fun classify(ip: String, ifaceName: String, displayName: String): NetworkEndpoint? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull() ?: return null }
        if (octets.any { it !in 0..255 }) return null

        val a = octets[0]
        val b = octets[1]
        val c = octets[2]

        // Filter loopback, link-local (APIPA), benchmarking/fake-ip (198.18.0.0/15), and CGNAT/Tailscale (100.64.0.0/10).
        if (a == 127) return null
        if (a == 169 && b == 254) return null
        if (a == 198 && (b == 18 || b == 19)) return null
        if (a == 100 && b in 64..127) return null

        // Only allow RFC 1918 private ranges.
        val isPrivate = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        if (!isPrivate) return null

        val combined = "$ifaceName $displayName".lowercase(Locale.ROOT)
        val isHotspotSubnet = (a == 192 && b == 168 && (c == 137 || c == 43 || c == 49)) ||
            (a == 172 && b == 20 && c == 10)
        val isHotspotName = hotspotNameKeywords.any { it in combined }
        if (isHotspotName || isHotspotSubnet) {
            return NetworkEndpoint(
                ip = ip,
                ifaceName = ifaceName,
                displayName = displayName.ifBlank { ifaceName }.ifBlank { "移动热点" },
                group = "hotspot",
            )
        }

        if (virtualAdapterKeywords.any { keyword -> matchesAdapterKeyword(combined, keyword) }) {
            return null
        }

        return NetworkEndpoint(
            ip = ip,
            ifaceName = ifaceName,
            displayName = displayName.ifBlank { ifaceName }.ifBlank { "局域网" },
            group = "lan",
        )
    }

    fun detectAll(): List<NetworkEndpoint> = runCatching {
        val seen = LinkedHashMap<String, NetworkEndpoint>()
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .forEach { iface ->
                val ifaceName = iface.name.orEmpty()
                val displayName = iface.displayName.orEmpty()
                iface.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .forEach { addr ->
                        val ip = addr.hostAddress.orEmpty()
                        val ep = classify(ip, ifaceName, displayName)
                        if (ep != null && !seen.containsKey(ep.ip)) {
                            seen[ep.ip] = ep
                        }
                    }
            }
        seen.values.toList()
    }.getOrDefault(emptyList())

    private fun matchesAdapterKeyword(combined: String, keyword: String): Boolean {
        if (keyword.length <= 3 && keyword.all { it.isLetter() }) {
            return Regex("(^|[^a-z0-9])${Regex.escape(keyword)}([0-9]*([^a-z0-9]|$))").containsMatchIn(combined)
        }
        return keyword in combined
    }
}

class WebConsoleServer(
    private val uiPort: Int,
    private val state: GatewayState,
    private val gateway: LocalGateway,
    private val signer: DesktopChromeSigner,
    private val recoveryCache: RecoveryCacheStore,
    private val captures: RawTrafficStore,
    private val tunnel: CloudflareTunnelClient,
    private val logs: RuntimeLogStore,
) : Closeable {
    companion object {
        private val exportJson = Json {
            encodeDefaults = true
            prettyPrint = true
        }
    }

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
                method == HttpMethod.Get && path == "/api/captures" -> {
                    val category = call.request.queryParameters["category"]?.trim().orEmpty()
                    val query = call.request.queryParameters["q"]?.trim().orEmpty()
                    respondJson(call, buildCapturesListJson(category, query))
                }
                method == HttpMethod.Post && path == "/api/captures/clear" -> {
                    captures.clear()
                    respondJson(call, buildCapturesListJson("", ""))
                }
                method == HttpMethod.Get && path.matches(Regex("^/api/captures/[^/]+$")) -> {
                    val id = path.split("/")[3]
                    val preview = captures.preview(id)
                    if (preview == null) {
                        respondJson(call, objectOf("error" to value("找不到该条请求与响应记录")), HttpStatusCode.NotFound)
                    } else {
                        respondJson(call, buildCaptureDetailJson(preview.traffic, preview.clientRequestTruncated, preview.truncatedWireIndices))
                    }
                }
                method == HttpMethod.Get && path.matches(Regex("^/api/captures/[^/]+/export$")) -> {
                    val id = path.split("/")[3]
                    val part = call.request.queryParameters["part"]?.trim()?.lowercase(Locale.ROOT).orEmpty().ifBlank { "all" }
                    val round = call.request.queryParameters["round"]?.toIntOrNull() ?: 0
                    handleCaptureExport(call, id, part, round)
                }
                method == HttpMethod.Post && path == "/api/tunnel/config" -> {
                    val body = readJsonObject(call)
                    handleTunnelConfig(call, body)
                }
                method == HttpMethod.Post && path == "/api/tunnel/reconnect" -> {
                    val cfg = state.snapshot.config
                    if (!cfg.cloudflareTunnelEnabled || cfg.cloudflareTunnelToken.isBlank()) {
                        respondJson(call, objectOf("error" to value("Cloudflare Tunnel 未启用或未配置 Token")), HttpStatusCode.BadRequest)
                    } else if (gateway.phase.value != GatewayPhase.RUNNING) {
                        respondJson(call, objectOf("error" to value("请先启动网关后再重连隧道")), HttpStatusCode.BadRequest)
                    } else {
                        tunnel.start(cfg.cloudflareTunnelToken, cfg.cloudflareTunnelConnections)
                        respondJson(call, buildStatusJson())
                    }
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
                            recoveryMaxSlots = body["recoveryMaxSlots"].integer ?: cur.config.recoveryMaxSlots,
                            recoveryLimitMB = body["recoveryLimitMB"].integer ?: cur.config.recoveryLimitMB,
                            recoveryRetentionHours = body["recoveryRetentionHours"].integer ?: cur.config.recoveryRetentionHours,
                            saveCaptures = body["saveCaptures"].boolean ?: cur.config.saveCaptures,
                            captureHours = body["captureHours"].integer ?: cur.config.captureHours,
                            captureLimitMB = body["captureLimitMB"].integer ?: cur.config.captureLimitMB,
                        ).normalized()
                        cur.copy(config = next)
                    }
                    recoveryCache.prune()
                    captures.prune()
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

    private suspend fun handleTunnelConfig(call: ApplicationCall, body: JsonObject) {
        val clearToken = body["clearToken"].boolean == true
        val incomingToken = body["token"].text
        val requestedEnabled = body["enabled"].boolean
        val requestedConnections = body["connections"].integer
        val requestedKeepalive = body["preHeaderKeepalive"].boolean

        val curCfg = state.snapshot.config
        val nextRawToken = when {
            clearToken -> ""
            incomingToken != null -> {
                val trimmed = incomingToken.trim()
                if (trimmed.isEmpty()) "" else (CloudflareTunnelToken.extractRawToken(trimmed) ?: trimmed)
            }
            else -> curCfg.cloudflareTunnelToken
        }

        if (nextRawToken.isNotEmpty() && runCatching { CloudflareTunnelToken.parse(nextRawToken) }.isFailure) {
            respondJson(call, objectOf("error" to value("Tunnel Token 格式无效，请粘贴完整的 eyJ... Token 或 cloudflared 安装命令")), HttpStatusCode.BadRequest)
            return
        }

        val nextEnabled = when {
            clearToken -> false
            requestedEnabled != null -> requestedEnabled
            else -> curCfg.cloudflareTunnelEnabled
        }

        if (nextEnabled && nextRawToken.isEmpty()) {
            respondJson(call, objectOf("error" to value("请先配置有效的 Cloudflare Tunnel Token")), HttpStatusCode.BadRequest)
            return
        }

        val needsAutoKey = nextEnabled && !LocalApiKey.valid(LocalApiKey.normalize(curCfg.apiKey))
        state.update { cur ->
            val next = cur.config.copy(
                cloudflareTunnelEnabled = nextEnabled,
                cloudflareTunnelToken = nextRawToken,
                cloudflareTunnelConnections = requestedConnections ?: cur.config.cloudflareTunnelConnections,
                tunnelPreHeaderKeepalive = requestedKeepalive ?: cur.config.tunnelPreHeaderKeepalive,
                apiKey = if (needsAutoKey) LocalApiKey.generate() else cur.config.apiKey,
            ).normalized()
            cur.copy(config = next)
        }
        respondJson(call, buildStatusJson())
    }

    private suspend fun handleCaptureExport(call: ApplicationCall, id: String, part: String, round: Int) {
        val shortId = id.take(8)
        when (part) {
            "client_request" -> {
                val detail = captures.preview(id)?.traffic
                if (detail == null) {
                    call.respondText("Not Found", status = HttpStatusCode.NotFound)
                    return
                }
                val requestLine = listOf(detail.summary.method, detail.summary.clientPath).filter { it.isNotBlank() }.joinToString(" ")
                val writer = StringWriter()
                val ok = captures.exportClientRequest(id, detail.clientRequestHeaders, requestLine) { writer }
                if (!ok) {
                    call.respondText("Not Found", status = HttpStatusCode.NotFound)
                    return
                }
                respondDownload(call, "capture-$shortId-client-request.txt", ContentType.Text.Plain, writer.toString())
            }
            "wire_request" -> {
                val preview = captures.preview(id)?.traffic
                if (preview == null) {
                    call.respondText("Not Found", status = HttpStatusCode.NotFound)
                    return
                }
                val wireIndex = if (preview.upstreamRounds.isNotEmpty()) round.coerceIn(0, preview.upstreamRounds.lastIndex) else -1
                val writer = StringWriter()
                val ok = captures.exportWireRequest(id, wireIndex) { writer }
                if (!ok) {
                    call.respondText("Not Found", status = HttpStatusCode.NotFound)
                    return
                }
                val suffix = if (wireIndex >= 0) "wire-round-${wireIndex + 1}" else "wire"
                respondDownload(call, "capture-$shortId-$suffix.json", ContentType.Application.Json, writer.toString())
            }
            "upstream_raw" -> {
                val detail = captures.detail(id) ?: return call.respondText("Not Found", status = HttpStatusCode.NotFound)
                val text = if (detail.upstreamRounds.isNotEmpty()) {
                    detail.upstreamRounds.getOrNull(round.coerceIn(0, detail.upstreamRounds.lastIndex))?.rawResponse.orEmpty()
                } else {
                    detail.upstreamRawResponse
                }
                respondDownload(call, "capture-$shortId-upstream-raw.txt", ContentType.Text.Plain, text)
            }
            "upstream_merged" -> {
                val detail = captures.detail(id) ?: return call.respondText("Not Found", status = HttpStatusCode.NotFound)
                respondDownload(call, "capture-$shortId-upstream-merged.txt", ContentType.Text.Plain, detail.upstreamMergedResponse)
            }
            "client_raw" -> {
                val detail = captures.detail(id) ?: return call.respondText("Not Found", status = HttpStatusCode.NotFound)
                respondDownload(call, "capture-$shortId-client-raw.txt", ContentType.Text.Plain, detail.clientRawResponse)
            }
            "client_merged" -> {
                val detail = captures.detail(id) ?: return call.respondText("Not Found", status = HttpStatusCode.NotFound)
                respondDownload(call, "capture-$shortId-client-merged.txt", ContentType.Text.Plain, detail.clientMergedResponse)
            }
            else -> {
                val detail = captures.detail(id) ?: return call.respondText("Not Found", status = HttpStatusCode.NotFound)
                val payload = exportJson.encodeToString(detail)
                respondDownload(call, "capture-$shortId-full.json", ContentType.Application.Json, payload)
            }
        }
    }

    private suspend fun respondDownload(call: ApplicationCall, filename: String, contentType: ContentType, text: String) {
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, filename).toString(),
        )
        call.respondText(text, contentType.withCharset(Charsets.UTF_8))
    }

    private fun buildStatusJson(): JsonObject {
        val cfg = state.snapshot.config
        val port = gateway.boundPort ?: cfg.port
        val browserExe = ChromeLocator.findExecutable()
        val chrome = browserExe?.absolutePath.orEmpty()
        val browserName = ChromeLocator.browserDisplayName(browserExe)
        val hostName = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("Windows PC")
        val endpoints = NetworkAddressClassifier.detectAll()
        val lanEndpoints = endpoints.filter { it.group == "lan" }
        val hotspotEndpoints = endpoints.filter { it.group == "hotspot" }
        val tunnelStatus = tunnel.status.value
        val hasValidTunnelToken = cfg.cloudflareTunnelToken.isNotBlank() &&
            runCatching { CloudflareTunnelToken.parse(cfg.cloudflareTunnelToken) }.isSuccess
        val phase = gateway.phase.value
        val phaseLabel = when (phase) {
            GatewayPhase.RUNNING -> "运行中"
            GatewayPhase.STARTING -> "启动中"
            GatewayPhase.STOPPED -> "已停止"
        }
        val captureList = captures.summaries.value

        return objectOf(
            "phase" to value(phase.name),
            "phaseLabel" to value(phaseLabel),
            "port" to value(port),
            "uiPort" to value(uiPort),
            "allowLan" to value(cfg.allowLan),
            "lanIps" to JsonArray(endpoints.mapNotNull { value(it.ip) }),
            "networkGroups" to objectOf(
                "local" to objectOf(
                    "label" to value("本机回环 (127.0.0.1)"),
                    "ip" to value("127.0.0.1"),
                    "apiUrl" to value("http://127.0.0.1:$port/v1"),
                    "geminiUrl" to value("http://127.0.0.1:$port"),
                    "uiUrl" to value("http://127.0.0.1:$uiPort"),
                ),
                "lan" to JsonArray(lanEndpoints.map { ep -> endpointToJson(ep, port) }),
                "hotspot" to JsonArray(hotspotEndpoints.map { ep -> endpointToJson(ep, port) }),
            ),
            "apiKey" to value(cfg.apiKey),
            "openaiBaseUrl" to value("http://127.0.0.1:$port/v1"),
            "geminiBaseUrl" to value("http://127.0.0.1:$port"),
            "keepOnDisconnect" to value(cfg.keepOnDisconnect),
            "unwrapReplyToolCalls" to value(cfg.unwrapReplyToolCalls),
            "recoveryMaxSlots" to value(cfg.recoveryMaxSlots),
            "recoveryLimitMB" to value(cfg.recoveryLimitMB),
            "recoveryRetentionHours" to value(cfg.recoveryRetentionHours),
            "recoveryStorageBytes" to value(recoveryCache.storageBytes()),
            "saveCaptures" to value(cfg.saveCaptures),
            "captureHours" to value(cfg.captureHours),
            "captureLimitMB" to value(cfg.captureLimitMB),
            "captureCount" to value(captureList.size),
            "captureTotalBytes" to value(captureList.sumOf { it.byteSize }),
            "cloudflareTunnel" to objectOf(
                "enabled" to value(cfg.cloudflareTunnelEnabled),
                "hasValidToken" to value(hasValidTunnelToken),
                "maskedToken" to value(if (hasValidTunnelToken) maskTunnelToken(cfg.cloudflareTunnelToken) else ""),
                "connections" to value(cfg.cloudflareTunnelConnections),
                "preHeaderKeepalive" to value(cfg.tunnelPreHeaderKeepalive),
                "phase" to value(tunnelStatus.phase.name),
                "phaseLabel" to value(tunnelStatus.phase.label),
                "location" to value(tunnelStatus.location),
                "hostnames" to JsonArray(tunnelStatus.hostnames.mapNotNull(::value)),
                "error" to value(tunnelStatus.error),
                "activeConnections" to value(tunnelStatus.activeConnections),
                "targetConnections" to value(tunnelStatus.targetConnections),
            ),
            "hostName" to value(hostName),
            "browserName" to value(browserName),
            "chromeDetected" to value(chrome.isNotEmpty()),
            "chromePath" to value(chrome),
            "accountCount" to value(state.snapshot.accounts.size),
            "availableAccountCount" to value(state.snapshot.accounts.count { it.available }),
            "regionPause" to value(state.snapshot.regionPause),
        )
    }

    private fun endpointToJson(ep: NetworkEndpoint, port: Int): JsonObject = objectOf(
        "ip" to value(ep.ip),
        "label" to value(ep.displayName),
        "iface" to value(ep.ifaceName),
        "apiUrl" to value("http://${ep.ip}:$port/v1"),
        "geminiUrl" to value("http://${ep.ip}:$port"),
        "uiUrl" to value("http://${ep.ip}:$uiPort"),
    )



    private fun maskTunnelToken(token: String): String {
        val clean = token.trim()
        if (clean.length <= 16) return "••••••••"
        return "${clean.take(8)}…${clean.takeLast(6)}"
    }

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
        val cfg = state.snapshot.config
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
        return objectOf(
            "pendingReplayId" to value(pendingId),
            "maxSlots" to value(cfg.recoveryMaxSlots),
            "limitMB" to value(cfg.recoveryLimitMB),
            "retentionHours" to value(cfg.recoveryRetentionHours),
            "storageBytes" to value(recoveryCache.storageBytes()),
            "entries" to JsonArray(items),
        )
    }

    private fun buildCapturesListJson(categoryFilter: String, query: String): JsonObject {
        val cfg = state.snapshot.config
        val all = captures.summaries.value
        val filtered = all.filter { entry ->
            val catOk = when (categoryFilter.uppercase(Locale.ROOT)) {
                "CHAT" -> entry.category == CaptureCategory.CHAT
                "CONTROL" -> entry.category == CaptureCategory.CONTROL
                else -> true
            }
            if (!catOk) return@filter false
            if (query.isEmpty()) return@filter true
            val q = query.lowercase(Locale.ROOT)
            entry.model.lowercase(Locale.ROOT).contains(q) ||
                entry.clientPath.lowercase(Locale.ROOT).contains(q) ||
                entry.accountLabel.lowercase(Locale.ROOT).contains(q) ||
                entry.protocolKind.lowercase(Locale.ROOT).contains(q) ||
                entry.httpStatus.toString().contains(q) ||
                entry.errorMessage.orEmpty().lowercase(Locale.ROOT).contains(q)
        }
        val items = filtered.map { entry ->
            objectOf(
                "id" to value(entry.id),
                "createdAt" to value(entry.createdAt),
                "category" to value(entry.category.name),
                "categoryLabel" to value(entry.category.label),
                "method" to value(entry.method),
                "clientPath" to value(entry.clientPath),
                "protocolKind" to value(entry.protocolKind),
                "model" to value(entry.model),
                "accountLabel" to value(entry.accountLabel),
                "stream" to value(entry.stream),
                "httpStatus" to value(entry.httpStatus),
                "durationMs" to value(entry.durationMs),
                "byteSize" to value(entry.byteSize),
                "errorMessage" to value(entry.errorMessage),
            )
        }
        return objectOf(
            "saveCaptures" to value(cfg.saveCaptures),
            "captureHours" to value(cfg.captureHours),
            "captureLimitMB" to value(cfg.captureLimitMB),
            "totalCount" to value(all.size),
            "totalBytes" to value(all.sumOf { it.byteSize }),
            "entries" to JsonArray(items),
        )
    }

    private fun buildCaptureDetailJson(
        traffic: CapturedTraffic,
        clientRequestTruncated: Boolean,
        truncatedWireIndices: Set<Int>,
    ): JsonObject {
        val s = traffic.summary
        val rounds = traffic.upstreamRounds.mapIndexed { idx, round ->
            objectOf(
                "index" to value(idx),
                "number" to value(round.number),
                "wireBody" to value(round.wireBody),
                "rawResponse" to value(round.rawResponse),
                "wireTruncated" to value(idx in truncatedWireIndices),
            )
        }
        return objectOf(
            "summary" to objectOf(
                "id" to value(s.id),
                "createdAt" to value(s.createdAt),
                "category" to value(s.category.name),
                "categoryLabel" to value(s.category.label),
                "method" to value(s.method),
                "clientPath" to value(s.clientPath),
                "protocolKind" to value(s.protocolKind),
                "model" to value(s.model),
                "accountLabel" to value(s.accountLabel),
                "stream" to value(s.stream),
                "httpStatus" to value(s.httpStatus),
                "durationMs" to value(s.durationMs),
                "byteSize" to value(s.byteSize),
                "errorMessage" to value(s.errorMessage),
            ),
            "clientRequestHeaders" to value(traffic.clientRequestHeaders),
            "clientRequestBody" to value(traffic.clientRequestBody),
            "clientRequestTruncated" to value(clientRequestTruncated),
            "upstreamWireBody" to value(traffic.upstreamWireBody),
            "upstreamWireTruncated" to value(-1 in truncatedWireIndices),
            "upstreamRawResponse" to value(traffic.upstreamRawResponse),
            "upstreamRounds" to JsonArray(rounds),
            "upstreamMergedResponse" to value(traffic.upstreamMergedResponse),
            "clientRawResponse" to value(traffic.clientRawResponse),
            "clientMergedResponse" to value(traffic.clientMergedResponse),
        )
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
