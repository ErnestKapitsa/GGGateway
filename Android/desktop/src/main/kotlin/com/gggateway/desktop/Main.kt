package com.gggateway.desktop

import com.gggateway.gateway.CloudflareTunnelClient
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.InvocationStore
import com.gggateway.gateway.LocalApiKey
import com.gggateway.gateway.LocalGateway
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.PlaygroundClient
import com.gggateway.gateway.RawTrafficStore
import com.gggateway.gateway.RecoveryCacheStore
import com.gggateway.gateway.RuntimeLogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.BindException
import java.util.concurrent.CountDownLatch

fun main(args: Array<String>) = runBlocking {
    val parsed = parseArgs(args)
    val dataDir = parsed.dataDir
    dataDir.mkdirs()

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val prefsStore = DesktopPreferencesStore(dataDir.resolve("preferences.json"))
    val initialPrefs = prefsStore.loadOrCreate()
    val state = GatewayState(initialPrefs) { prefsStore.save(it) }
    val configProvider = { state.snapshot.config }

    val logs = RuntimeLogStore(dataDir.resolve("runtime-logs"), configProvider, scope)
    val invocations = InvocationStore(dataDir.resolve("invocations"), configProvider)
    val captures = RawTrafficStore(dataDir.resolve("captures"), configProvider)
    val recoveryCache = RecoveryCacheStore(dataDir.resolve("recovery-cache.json"), config = configProvider)
    captures.load()
    recoveryCache.load()

    val signer = DesktopChromeSigner(
        dataDir = dataDir,
        state = state,
        logs = logs,
        onRegionPaused = { msg -> state.update { it.copy(regionPause = msg) } },
    )
    val client = PlaygroundClient(state, signer, logs, captures)
    val gateway = LocalGateway(
        state = state,
        upstream = client,
        invocations = invocations,
        logs = logs,
        captures = captures,
        recoveryCache = recoveryCache,
    )
    val tunnel = CloudflareTunnelClient(
        localPortProvider = { gateway.boundPort },
        apiKeyProvider = { state.snapshot.config.apiKey },
        tunnelOriginToken = gateway.tunnelOriginToken,
        logs = logs,
        clientArch = desktopClientArch(),
    )
    val console = WebConsoleServer(
        uiPort = parsed.uiPort,
        state = state,
        gateway = gateway,
        signer = signer,
        recoveryCache = recoveryCache,
        captures = captures,
        tunnel = tunnel,
        logs = logs,
    )
    val discovery = LanDiscoveryResponder(
        uiPort = parsed.uiPort,
        state = state,
        gateway = gateway,
        logs = logs,
    )

    // Keep Cloudflare Tunnel lifecycle synchronized with gateway phase and settings.
    val tunnelSyncJob = scope.launch(Dispatchers.IO) {
        combine(
            gateway.phase,
            state.state.map { settings ->
                val cfg = settings.config
                val validKey = LocalApiKey.valid(LocalApiKey.normalize(cfg.apiKey))
                Triple(
                    cfg.cloudflareTunnelEnabled && validKey,
                    cfg.cloudflareTunnelToken.trim(),
                    cfg.cloudflareTunnelConnections.coerceIn(
                        CloudflareTunnelClient.MIN_CONNECTIONS,
                        CloudflareTunnelClient.MAX_CONNECTIONS,
                    ),
                )
            },
        ) { phase, (enabled, token, connections) ->
            if (phase == GatewayPhase.RUNNING && enabled && token.isNotBlank()) token to connections else null
        }.distinctUntilChanged().collect { active ->
            if (active != null) {
                runCatching { tunnel.start(active.first, active.second) }
                    .onFailure { error -> logs.log("Tunnel", "启动 Cloudflare 隧道失败：${error.message}", LogLevel.WARN) }
            } else {
                runCatching { tunnel.stop() }
            }
        }
    }

    try {
        gateway.start()
        console.start()
        discovery.start()
    } catch (err: Throwable) {
        val isBind = err is BindException || err.cause is BindException || err.message.orEmpty().contains("Address already in use", ignoreCase = true)
        if (isBind) {
            System.err.println("\n[提示] 端口被占用，GGGateway PC 网页版可能已经在运行中。请直接打开浏览器访问 http://127.0.0.1:${parsed.uiPort} 。")
        } else {
            System.err.println("\n[启动失败] ${err.message}")
        }
        runCatching { discovery.close() }
        runCatching { console.close() }
        runCatching { gateway.stop() }
        runCatching { signer.close() }
        return@runBlocking
    }

    val apiPort = gateway.boundPort ?: state.snapshot.config.port
    val uiUrl = "http://127.0.0.1:${parsed.uiPort}"
    logs.log("Desktop", "GGGateway PC 网页版已启动：API=http://127.0.0.1:$apiPort/v1 | 控制台=$uiUrl")
    println("============================================================")
    println("  GGGateway PC 网页版已启动")
    println("  控制台地址 : $uiUrl")
    println("  OpenAI URL : http://127.0.0.1:$apiPort/v1")
    println("  API Key    : ${state.snapshot.config.apiKey.ifBlank { "(未设置)" }}")
    println("  数据目录   : ${dataDir.absolutePath}")
    println("  按 Ctrl+C 停止服务")
    println("============================================================")

    // Background session keep-alive every 20 minutes to prevent idle cookie expiration.
    val keepAliveJob = scope.launch(Dispatchers.IO) {
        while (isActive) {
            delay(20 * 60_000L)
            signer.keepAliveAll()
        }
    }

    if (!parsed.noOpen) {
        openInBrowser(uiUrl, logs)
    }

    val latch = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(Thread {
        keepAliveJob.cancel()
        tunnelSyncJob.cancel()
        runCatching { discovery.close() }
        runCatching { runBlocking { tunnel.stop() } }
        runCatching { runBlocking { gateway.stop() } }
        runCatching { console.close() }
        runCatching { signer.close() }
        latch.countDown()
    })
    latch.await()
}

private fun desktopClientArch(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val arch = System.getProperty("os.arch").orEmpty().lowercase()
    val osTag = when {
        "win" in os -> "windows"
        "mac" in os || "darwin" in os -> "darwin"
        else -> "linux"
    }
    val archTag = when {
        "aarch64" in arch || "arm64" in arch -> "arm64"
        "64" in arch -> "amd64"
        else -> "386"
    }
    return "${osTag}_${archTag}"
}

private data class CliOptions(
    val dataDir: File,
    val uiPort: Int,
    val noOpen: Boolean,
)

private fun parseArgs(args: Array<String>): CliOptions {
    var dataDir = File(System.getenv("GG_DATA_DIR") ?: "${System.getProperty("user.home")}${File.separator}.gggateway-pc")
    var uiPort = System.getenv("GG_UI_PORT")?.toIntOrNull() ?: 18081
    var noOpen = false
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--data-dir" -> args.getOrNull(++i)?.let { dataDir = File(it) }
            "--ui-port" -> args.getOrNull(++i)?.toIntOrNull()?.let { uiPort = it }
            "--no-open" -> noOpen = true
        }
        i++
    }
    return CliOptions(dataDir = dataDir, uiPort = uiPort, noOpen = noOpen)
}

private fun openInBrowser(url: String, logs: RuntimeLogStore) {
    runCatching {
        val chrome = ChromeLocator.findExecutable()
        if (chrome != null) {
            ProcessBuilder(chrome.absolutePath, url).start()
        } else if (System.getProperty("os.name").lowercase().contains("win")) {
            ProcessBuilder("cmd", "/c", "start", "", url).start()
        }
    }.onFailure { err ->
        logs.log("Desktop", "自动打开浏览器失败，请手动访问 $url（${err.message}）", LogLevel.WARN)
    }
}
